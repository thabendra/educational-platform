package com.sparta.platform.outbox;

import java.time.Duration;

/**
 * How long a refused row waits before its next try (PLT-04): the first wait is the poll interval, every further
 * failure doubles it, up to shared.outbox.retry-backoff-max-ms. With the defaults: 200 ms, 400 ms, 800 ms, 1.6 s,
 * 3.2 s, then 5 s for every try after that. Retries never stop for events.
 */
final class Backoff {

    /** 2^30 × the first wait is far beyond any cap; stops the shift from overflowing. */
    private static final int MAX_DOUBLINGS = 30;

    private final Duration first;
    private final Duration max;

    Backoff(Duration first, Duration max) {
        if (first.isNegative() || first.isZero() || max.compareTo(first) < 0) {
            throw new IllegalArgumentException("backoff needs 0 < first <= max: " + first + ", " + max);
        }
        this.first = first;
        this.max = max;
    }

    /**
     * The wait after a failure.
     *
     * @param failedBefore the row's attempts before this failure (0 for its first failure)
     */
    Duration after(int failedBefore) {
        int doublings = Math.clamp(failedBefore, 0, MAX_DOUBLINGS);
        long millis = first.toMillis() << doublings;
        return millis <= 0 || millis >= max.toMillis() ? max : Duration.ofMillis(millis);
    }
}
