package com.sparta.platform.listener;

import java.time.Duration;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * The listener metrics of PLT-05 (Prometheus names), for the dashboards and alerts of PLT-17:
 * <ul>
 *   <li>{@code listener_messages_total{queue, type, result=ok|duplicate|failed|no_handler}}: what happened to each
 *       received message (a message that can't be read counts as failed);</li>
 *   <li>{@code listener_handle_seconds{queue, type}}: the whole handling of one message (reading, transaction,
 *       handler), as a histogram for the p95 target of 2 s.</li>
 * </ul>
 * The DLQ and oldest-message alerts use SQS's own CloudWatch metrics (PLT-17).
 */
final class ListenerMetrics {

    enum Result { OK, DUPLICATE, FAILED, NO_HANDLER }

    private final MeterRegistry registry;

    ListenerMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    void counted(String queue, String type, Result result, Duration took) {
        String typeTag = type == null || type.isBlank() ? "unknown" : type;
        Counter.builder("listener.messages")
                .description("Messages received, by what happened to them")
                .tag("queue", queue)
                .tag("type", typeTag)
                .tag("result", result.name().toLowerCase(java.util.Locale.ROOT))
                .register(registry)
                .increment();
        Timer.builder("listener.handle")
                .description("The handling of one message: reading, transaction and handler")
                .tag("queue", queue)
                .tag("type", typeTag)
                .publishPercentileHistogram()
                .register(registry)
                .record(took);
    }
}
