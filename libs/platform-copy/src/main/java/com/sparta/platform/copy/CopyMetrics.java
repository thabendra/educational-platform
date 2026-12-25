package com.sparta.platform.copy;

import java.time.Duration;
import java.util.Objects;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * The copy metrics of PLT-06 (Prometheus names):
 * <ul>
 *   <li>{@code copy_apply_total{table, group, result=applied|stale}}: every event applied to a copy; stale means
 *       the copy already had that version or a newer one;</li>
 *   <li>{@code copy_apply_lag_seconds{table}}, a histogram: how long after the change at its owner an applied
 *       event reached the copy (NFR-DI-09: within a minute). Its alert belongs to PLT-17.</li>
 * </ul>
 */
final class CopyMetrics {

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

    private Counter apply(String table, String group, String result) {
        return Counter.builder("copy.apply")
                .description("Events applied to a copy table")
                .tag("table", table)
                .tag("group", group)
                .tag("result", result)
                .register(registry);
    }
}
