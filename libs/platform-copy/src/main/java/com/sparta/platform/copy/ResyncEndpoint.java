package com.sparta.platform.copy;

import java.util.Map;

import org.slf4j.MDC;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.Selector;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse;
import org.springframework.dao.DataAccessException;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.RestErrorMapper;
import com.sparta.platform.core.id.Ids;

/**
 * {@code POST /actuator/resync/{table}} (PLT-06), on the management port only (PLT-01), never through the gateway:
 * starts the resync of a copy now. 202 when this pod took the lease and started it, 409 JOB_RUNNING when a resync of
 * that table runs already on any pod (AC-11), 404 NOT_FOUND for a table this service has no copy of, 503 when the
 * database is down. Only declared table names are accepted; nothing from the path reaches SQL.
 * Errors use the one error body of contracts/openapi/common.yaml.
 */
@Endpoint(id = "resync")
public class ResyncEndpoint {

    private final ResyncJobs resyncs;

    public ResyncEndpoint(ResyncJobs resyncs) {
        this.resyncs = resyncs;
    }

    @WriteOperation
    public WebEndpointResponse<Object> resync(@Selector String table) {
        ResyncJobs.ManualRun answer;
        try {
            answer = resyncs.runNow(table);
        } catch (DataAccessException e) {
            return error(ErrorCode.SERVICE_UNAVAILABLE);
        }
        return switch (answer) {
            case STARTED -> new WebEndpointResponse<>(Map.of("table", table, "status", "started"), 202);
            case ALREADY_RUNNING -> error(ErrorCode.JOB_RUNNING);
            case UNKNOWN_TABLE -> error(ErrorCode.NOT_FOUND);
        };
    }

    private static WebEndpointResponse<Object> error(ErrorCode code) {
        String requestId = MDC.get("request_id");   // RequestIds.MDC_KEY of platform-starter (PLT-08)
        return new WebEndpointResponse<>(
                RestErrorMapper.toReply(code, null, null, requestId != null ? requestId : Ids.newId().toString()),
                code.httpStatus());
    }
}
