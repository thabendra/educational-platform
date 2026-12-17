package com.sparta.platform.outbox;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The outbox settings of contracts/config/config-catalogue.yaml (shared.outbox.*). No value is written
 * here: defaults come from the catalogue (through the platform starter), environment variables override
 * them. A missing or wrong value stops start-up with a message naming the setting.
 */
@ConfigurationProperties("sparta.outbox")
public record OutboxProperties(
        Integer pollIntervalMs,
        Integer batchSize,
        Integer publishTimeoutMs,
        Integer leaseSec,
        Integer retryBackoffMaxMs,
        Integer alertAgeSec,
        Integer maxPayloadBytes,
        Integer publishedRetentionDays) {

    public OutboxProperties {
        positive(pollIntervalMs, "sparta.outbox.poll-interval-ms");
        positive(batchSize, "sparta.outbox.batch-size");
        positive(publishTimeoutMs, "sparta.outbox.publish-timeout-ms");
        positive(leaseSec, "sparta.outbox.lease-sec");
        positive(retryBackoffMaxMs, "sparta.outbox.retry-backoff-max-ms");
        positive(alertAgeSec, "sparta.outbox.alert-age-sec");
        positive(maxPayloadBytes, "sparta.outbox.max-payload-bytes");
        positive(publishedRetentionDays, "sparta.outbox.published-retention-days");
        // A send must end long before its rows' lease does, or a second pod could send them meanwhile.
        if (publishTimeoutMs >= leaseSec * 1000L) {
            throw new IllegalArgumentException(
                    "sparta.outbox.publish-timeout-ms must be less than sparta.outbox.lease-sec");
        }
    }

    public Duration pollInterval() {
        return Duration.ofMillis(pollIntervalMs);
    }

    public Duration publishTimeout() {
        return Duration.ofMillis(publishTimeoutMs);
    }

    public Duration lease() {
        return Duration.ofSeconds(leaseSec);
    }

    public Duration retryBackoffMax() {
        return Duration.ofMillis(retryBackoffMaxMs);
    }

    public Duration alertAge() {
        return Duration.ofSeconds(alertAgeSec);
    }

    public Duration publishedRetention() {
        return Duration.ofDays(publishedRetentionDays);
    }

    private static void positive(Integer value, String setting) {
        if (value == null) {
            throw new IllegalArgumentException("missing setting " + setting);
        }
        if (value <= 0) {
            throw new IllegalArgumentException(setting + " must be positive");
        }
    }
}
