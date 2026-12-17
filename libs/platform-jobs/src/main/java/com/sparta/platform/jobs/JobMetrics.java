package com.sparta.platform.jobs;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * The job metrics of PLT-07 (Prometheus names):
 * <ul>
 *   <li>{@code job_runs_total{job, result=ok|failed|skipped}};</li>
 *   <li>{@code job_duration_seconds{job}}, a histogram of the runs that ran here;</li>
 *   <li>{@code job_rows_deleted_total{job}}, the rows a job reported;</li>
 *   <li>{@code job_last_success_timestamp{job}}, in seconds since 1970, read from job_lock.last_success_at
 *       at each scrape, so it is the same on every pod and survives restarts (AC-8). It has no value
 *       (NaN) before the job's first success, or while the database can't be read.</li>
 * </ul>
 * The alert "no success within 2 periods" on the last metric belongs to PLT-17.
 */
public final class JobMetrics {

    private static final Logger log = LoggerFactory.getLogger(JobMetrics.class);

    private static final String LAST_SUCCESS = "SELECT last_success_at FROM job_lock WHERE name = ?";

    private final MeterRegistry registry;
    private final JdbcTemplate jdbc;

    public JobMetrics(MeterRegistry registry, JdbcTemplate jdbc) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    }

    /** Creates the job's meters, so they show up (at 0) before its first run. */
    public void register(String job) {
        for (String result : List.of("ok", "failed", "skipped")) {
            runs(job, result);
        }
        duration(job);
        rows(job);
        Gauge.builder("job.last.success.timestamp", this, m -> m.lastSuccessSeconds(job))
                .description("When the job last succeeded, from job_lock (seconds since 1970)")
                .tag("job", job)
                .register(registry);
    }

    public void ok(String job, Duration took) {
        runs(job, "ok").increment();
        duration(job).record(took);
    }

    public void failed(String job, Duration took) {
        runs(job, "failed").increment();
        duration(job).record(took);
    }

    /** Another run held the lease: this pod did nothing. */
    public void skipped(String job) {
        runs(job, "skipped").increment();
    }

    public void rowsDeleted(String job, long rows) {
        if (rows > 0) {
            rows(job).increment(rows);
        }
    }

    /** job_lock.last_success_at in seconds since 1970, or NaN. */
    double lastSuccessSeconds(String job) {
        try {
            List<OffsetDateTime> times = jdbc.query(LAST_SUCCESS,
                    (rs, i) -> rs.getObject(1, OffsetDateTime.class), job);
            if (times.isEmpty() || times.getFirst() == null) {
                return Double.NaN;
            }
            return times.getFirst().toInstant().toEpochMilli() / 1000.0;
        } catch (DataAccessException e) {
            log.atWarn().addKeyValue("event", "job.metrics-unavailable").addKeyValue("job", job)
                    .addKeyValue("error", e.getClass().getName()).log("job.metrics-unavailable");
            return Double.NaN;
        }
    }

    private Counter runs(String job, String result) {
        return Counter.builder("job.runs").description("Scheduled job runs by result")
                .tags("job", job, "result", result).register(registry);
    }

    private Timer duration(String job) {
        return Timer.builder("job.duration").description("How long job runs take")
                .tag("job", job).publishPercentileHistogram().register(registry);
    }

    private Counter rows(String job) {
        return Counter.builder("job.rows.deleted").description("Rows deleted by jobs")
                .tag("job", job).register(registry);
    }
}
