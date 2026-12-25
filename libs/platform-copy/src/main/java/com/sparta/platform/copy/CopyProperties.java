package com.sparta.platform.copy;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The copy settings of contracts/config/config-catalogue.yaml (shared.copy.*). No value is written here: defaults
 * come from the catalogue (through the platform starter), environment variables override them. A missing or wrong
 * value stops start-up with a message naming the setting. (shared.copy.lag-alert-sec is only read by the alert,
 * PLT-17.)
 */
@ConfigurationProperties("sparta.copy")
public record CopyProperties(Integer resyncPageSize, Integer resyncPauseMs, String resyncWeeklyCron) {

    public CopyProperties {
        if (resyncPageSize == null) {
            throw new IllegalArgumentException("missing setting sparta.copy.resync-page-size");
        }
        if (resyncPageSize < 1 || resyncPageSize > ResyncJob.MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("sparta.copy.resync-page-size must be between 1 and "
                    + ResyncJob.MAX_PAGE_SIZE + ": " + resyncPageSize);
        }
        if (resyncPauseMs == null) {
            throw new IllegalArgumentException("missing setting sparta.copy.resync-pause-ms");
        }
        if (resyncPauseMs < 0) {
            throw new IllegalArgumentException("sparta.copy.resync-pause-ms must not be negative: " + resyncPauseMs);
        }
        if (resyncWeeklyCron == null || resyncWeeklyCron.isBlank()) {
            throw new IllegalArgumentException("missing setting sparta.copy.resync-weekly-cron");
        }
    }

    public Duration resyncPause() {
        return Duration.ofMillis(resyncPauseMs);
    }
}
