package com.sparta.platform.copy;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;

import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * The copy metrics of PLT-06 (Prometheus names):
 * <ul>
 *   <li>{@code copy_apply_total{table, group, result=applied|stale}}: every event applied to a copy; stale means
 *       the copy already had that version or a newer one;</li>
 *   <li>{@code copy_apply_lag_seconds{table}}, a histogram: how long after the change at its owner an applied
 *       event reached the copy (NFR-DI-09: within a minute). Its alert belongs to PLT-17;</li>
 *   <li>{@code copy_resync_rows_total{table, result=applied|stale}}: the rows of the resync job;</li>
 *   <li>{@code copy_resync_last_success_timestamp{table}}: when its last run finished, in seconds since 1970.</li>
 * </ul>
 */
final class CopyMetrics {

    private static final String LAST_SUCCESS = "SELECT last_success_at FROM job_lock WHERE name = ?";

    private final MeterRegistry registry;

    CopyMetrics(MeterRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry");
    }

    void applied(String table, String group) {
        apply(table, group, "applied").increment();
    }

    void stale(String table, String group) {
        apply(table, group, "stale").increment();
    }

    /** A negative lag (the owner's clock ahead of ours) counts as 0. */
    void lag(String table, Duration lag) {
        DistributionSummary.builder("copy.apply.lag")
                .description("Time from the change at the owner to the copy")
                .baseUnit("seconds")
                .tag("table", table)
                .publishPercentileHistogram()
                .register(registry)
                .record(Math.max(0, lag.toMillis()) / 1000.0);
    }

    /** The rows a resync page applied, or found already newer in the copy. */
    void resyncRows(String table, long applied, long stale) {
        resync(table, "applied").increment(applied);
        resync(table, "stale").increment(stale);
    }

    /**
     * Creates the resync meters of a table, so they show up (at 0) before its first run. The last success is read
     * from job_lock at each scrape, so it is the same on every pod and survives restarts; NaN before the first one,
     * or while the database can't be read. Alert "no successful resync for 8 days": PLT-17.
     */
    void registerResync(String table, String jobName, JdbcTemplate jdbc) {
        resync(table, "applied");
        resync(table, "stale");
        Gauge.builder("copy.resync.last.success.timestamp", () -> lastSuccess(jdbc, jobName))
                .description("When the resync of the copy last finished, from job_lock (seconds since 1970)")
                .tag("table", table)
                .register(registry);
    }

    private static double lastSuccess(JdbcTemplate jdbc, String jobName) {
        try {
            List<OffsetDateTime> at = jdbc.queryForList(LAST_SUCCESS, OffsetDateTime.class, jobName);
            return at.isEmpty() || at.get(0) == null ? Double.NaN : at.get(0).toEpochSecond();
        } catch (DataAccessException e) {
            return Double.NaN;
        }
    }

    private Counter resync(String table, String result) {
        return Counter.builder("copy.resync.rows")
                .description("Rows the resync job applied to a copy, or found already newer")
                .tag("table", table)
                .tag("result", result)
                .register(registry);
    }

    private Counter apply(String table, String group, String result) {
        return Counter.builder("copy.apply")
                .description("Events applied to a copy table")
                .tag("table", table)
                .tag("group", group)
                .tag("result", result)
                .register(registry);
    }
}
