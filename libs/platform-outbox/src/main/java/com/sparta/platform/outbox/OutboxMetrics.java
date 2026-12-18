package com.sparta.platform.outbox;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import com.sparta.platform.core.sql.SqlFiles;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * The outbox metrics of PLT-04 (Prometheus names), for the alerts of PLT-17:
 * <ul>
 *   <li>{@code outbox_unpublished_rows{kind}} and {@code outbox_oldest_unpublished_age_seconds{kind}}: rows waiting
 *       (not published, not given up), with kind {@code event} or {@code email}. Read from the database at a scrape
 *       (at most once a second), so every pod shows the same value. The "older than 60 s" alert watches
 *       kind="event": an email waiting an hour for its next try is normal (§5.6);</li>
 *   <li>{@code outbox_publish_total{destination, result=ok|failed}}: rows the broker accepted or refused;</li>
 *   <li>{@code outbox_publish_seconds{destination}}: each call to SNS, SQS or SES;</li>
 *   <li>{@code outbox_email_failed_total}: email rows given up after 24 h (the email-failed alert).</li>
 * </ul>
 */
final class OutboxMetrics {

    private static final long CACHE_NANOS = Duration.ofSeconds(1).toNanos();

    /** The last stats read: kind → {waiting, oldest age in seconds}. */
    private record Stats(long readAt, Map<String, double[]> byKind) {
    }

    private final MeterRegistry registry;
    private final Counter emailFailed;
    private volatile Stats stats = new Stats(System.nanoTime() - CACHE_NANOS, Map.of());

    OutboxMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.emailFailed = Counter.builder("outbox.email.failed")
                .description("Email rows given up after shared.outbox.email-give-up-hours")
                .register(registry);
    }

    /** The two gauges per kind, read from {@code jdbc} (sql/outbox/stats.sql). */
    OutboxMetrics withGauges(NamedParameterJdbcTemplate jdbc) {
        SqlFiles sql = SqlFiles.load(OutboxMetrics.class, "sql/outbox", "stats");
        for (String kind : new String[] {"event", "email"}) {
            // strongReference: a gauge keeps only a weak reference by default, and must not go blank if nothing
            // else holds this object.
            Gauge.builder("outbox.unpublished.rows", this, m -> m.read(jdbc, sql, kind, 0))
                    .strongReference(true)
                    .description("Outbox rows waiting to be sent (not published, not given up)")
                    .tag("kind", kind)
                    .register(registry);
            Gauge.builder("outbox.oldest.unpublished.age", this, m -> m.read(jdbc, sql, kind, 1))
                    .strongReference(true)
                    .description("How long the oldest waiting outbox row has waited")
                    .baseUnit("seconds")
                    .tag("kind", kind)
                    .register(registry);
        }
        return this;
    }

    /** One value of the cached stats; 0 when nothing of that kind waits, NaN while the database can't be read. */
    private double read(NamedParameterJdbcTemplate jdbc, SqlFiles sql, String kind, int column) {
        Stats current = stats;
        if (System.nanoTime() - current.readAt() >= CACHE_NANOS) {
            Map<String, double[]> byKind = new ConcurrentHashMap<>();
            try {
                jdbc.query(sql.get("stats"), rs -> {
                    byKind.put(rs.getString("kind"),
                            new double[] {rs.getLong("waiting"), rs.getDouble("oldest_age_seconds")});
                });
            } catch (RuntimeException e) {
                return Double.NaN;                           // the database is down: no value, no stale value
            }
            current = new Stats(System.nanoTime(), byKind);
            stats = current;
        }
        double[] values = current.byKind().get(kind);
        return values == null ? 0 : values[column];
    }

    void published(String destination, int rows) {
        publish(destination, "ok").increment(rows);
    }

    void refused(String destination, int rows) {
        publish(destination, "failed").increment(rows);
    }

    void call(String destination, Duration took) {
        Timer.builder("outbox.publish")
                .description("One call to SNS, SQS or SES")
                .tag("destination", destination)
                .publishPercentileHistogram()
                .register(registry)
                .record(took);
    }

    void emailFailed() {
        emailFailed.increment();
    }

    private Counter publish(String destination, String result) {
        return Counter.builder("outbox.publish")
                .description("Outbox rows the broker accepted (ok) or refused (failed)")
                .tag("destination", destination)
                .tag("result", result)
                .register(registry);
    }
}
