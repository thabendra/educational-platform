package com.sparta.platform.listener;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The listener settings of contracts/config/config-catalogue.yaml (shared.listener.*). No value is written here:
 * defaults come from the catalogue (through the platform starter), environment variables override them. A missing or
 * wrong value stops start-up with a message naming the setting. A queue's own batch size and concurrency in
 * events.yaml (x-consumer) win over these defaults.
 */
@ConfigurationProperties("sparta.listener")
public record ListenerProperties(
        Integer waitTimeSec,
        Integer batchSize,
        Integer concurrency,
        Integer handlerTimeoutSec,
        Integer stopTimeoutSec,
        Integer pauseOnFailureSec) {

    /** SQS limits: one receive returns at most 10 messages and long-polls at most 20 s. */
    static final int SQS_MAX_BATCH = 10;
    static final int SQS_MAX_WAIT_SEC = 20;

    public ListenerProperties {
        between(waitTimeSec, 0, SQS_MAX_WAIT_SEC, "sparta.listener.wait-time-sec");
        between(batchSize, 1, SQS_MAX_BATCH, "sparta.listener.batch-size");
        between(concurrency, 1, 1_000, "sparta.listener.concurrency");
        between(handlerTimeoutSec, 1, Integer.MAX_VALUE, "sparta.listener.handler-timeout-sec");
        between(stopTimeoutSec, 0, Integer.MAX_VALUE, "sparta.listener.stop-timeout-sec");
        between(pauseOnFailureSec, 1, Integer.MAX_VALUE, "sparta.listener.pause-on-failure-sec");
    }

    public Duration waitTime() {
        return Duration.ofSeconds(waitTimeSec);
    }

    public Duration handlerTimeout() {
        return Duration.ofSeconds(handlerTimeoutSec);
    }

    public Duration stopTimeout() {
        return Duration.ofSeconds(stopTimeoutSec);
    }

    public Duration pauseOnFailure() {
        return Duration.ofSeconds(pauseOnFailureSec);
    }

    private static void between(Integer value, int min, int max, String setting) {
        if (value == null) {
            throw new IllegalArgumentException("missing setting " + setting);
        }
        if (value < min || value > max) {
            throw new IllegalArgumentException(setting + " must be between " + min + " and " + max + ": " + value);
        }
    }
}
