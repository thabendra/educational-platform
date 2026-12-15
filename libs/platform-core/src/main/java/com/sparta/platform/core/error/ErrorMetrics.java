package com.sparta.platform.core.error;

import io.micrometer.core.instrument.Metrics;

/**
 * sparta_errors_total{code, channel}: one count per error reply, made by the mappers. It goes to
 * Micrometer's global registry, which Spring Boot joins to the service's own registry.
 */
final class ErrorMetrics {

    static final String NAME = "sparta.errors";

    private ErrorMetrics() {
    }

    static void count(ErrorCode code, String channel) {
        Metrics.counter(NAME, "code", code.name(), "channel", channel).increment();
    }
}
