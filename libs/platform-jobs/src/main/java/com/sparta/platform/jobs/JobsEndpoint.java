package com.sparta.platform.jobs;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.MDC;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.Selector;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.RestErrorMapper;
import com.sparta.platform.core.id.Ids;

/**
 * The jobs management endpoint (PLT-07), on the management port only (PLT-01), never through the gateway:
 * <ul>
 *   <li>{@code GET /actuator/jobs}: every job with its cron, last success, last failure and the pod running
 *       it now; read from job_lock, so every pod answers the same;</li>
 *   <li>{@code POST /actuator/jobs/{name}/run}: 202 when this pod took the lease and started the job,
 *       409 JOB_RUNNING when another run holds it (AC-9), 404 NOT_FOUND for an unknown job. Only registered
 *       job names are accepted; nothing from the path reaches SQL.</li>
 * </ul>
 * Errors use the one error body of contracts/openapi/common.yaml.
 */
@Endpoint(id = "jobs")
public class JobsEndpoint {

    private static final String RUN = "run";
    private static final String STATE = """
            SELECT name, last_success_at, last_failure_at, last_error,
                   CASE WHEN locked_until > now() THEN locked_by END AS running_on
              FROM job_lock""";

    private final JobScheduler scheduler;
    private final JdbcTemplate jdbc;

    public JobsEndpoint(JobScheduler scheduler, JdbcTemplate jdbc) {
        this.scheduler = scheduler;
        this.jdbc = jdbc;
    }

    /** One job in the list. Times are null when it has not succeeded or failed yet; runningOn when idle. */
    public record JobView(String name, String cron, Instant lastSuccessAt, Instant lastFailureAt, String lastError,
            String runningOn) {
    }

    @ReadOperation
    public WebEndpointResponse<Object> jobs() {
        Map<String, JobView> state = new HashMap<>();
        try {
            jdbc.query(STATE, rs -> {
                state.put(rs.getString("name"), new JobView(rs.getString("name"), null,
                        instant(rs.getObject("last_success_at", OffsetDateTime.class)),
                        instant(rs.getObject("last_failure_at", OffsetDateTime.class)),
                        rs.getString("last_error"), rs.getString("running_on")));
            });
        } catch (DataAccessException e) {
            return error(ErrorCode.SERVICE_UNAVAILABLE);
        }
        List<JobView> result = new ArrayList<>();
        scheduler.crons().forEach((name, cron) -> {
            JobView s = state.get(name);
            result.add(s == null ? new JobView(name, cron, null, null, null, null)
                    : new JobView(name, cron, s.lastSuccessAt(), s.lastFailureAt(), s.lastError(), s.runningOn()));
        });
        return new WebEndpointResponse<>(result, WebEndpointResponse.STATUS_OK);
    }

    @WriteOperation
    public WebEndpointResponse<Object> run(@Selector String name, @Selector String action) {
        if (!RUN.equals(action)) {
            return error(ErrorCode.NOT_FOUND);
        }
        JobScheduler.ManualRun answer;
        try {
            answer = scheduler.runNow(name);
        } catch (DataAccessException e) {
            return error(ErrorCode.SERVICE_UNAVAILABLE);
        }
        return switch (answer) {
            case STARTED -> new WebEndpointResponse<>(Map.of("job", name, "status", "started"), 202);
            case ALREADY_RUNNING -> error(ErrorCode.JOB_RUNNING);
            case UNKNOWN_JOB -> error(ErrorCode.NOT_FOUND);
        };
    }

    private static WebEndpointResponse<Object> error(ErrorCode code) {
        String requestId = MDC.get("request_id");   // RequestIds.MDC_KEY of platform-starter (PLT-08)
        return new WebEndpointResponse<>(
                RestErrorMapper.toReply(code, null, null, requestId != null ? requestId : Ids.newId().toString()),
                code.httpStatus());
    }

    private static Instant instant(OffsetDateTime time) {
        return time == null ? null : time.toInstant();
    }
}
