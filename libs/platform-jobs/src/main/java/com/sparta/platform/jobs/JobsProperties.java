package com.sparta.platform.jobs;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The job settings of contracts/config/config-catalogue.yaml: shared.jobs.*, shared.purge.* and the job
 * statement timeout of shared.service.* (PLT-01). No value is written here: defaults come from the
 * catalogue (through the platform starter), environment variables override them. A missing value stops
 * start-up with a message naming the setting.
 */
@ConfigurationProperties("sparta")
public record JobsProperties(Jobs jobs, Purge purge, Service service) {

    public JobsProperties {
        require(jobs, "sparta.jobs.*");
        require(purge, "sparta.purge.*");
        require(service, "sparta.service.job-statement-timeout-ms");
    }

    /** shared.jobs.*: the lease and the random start offset. */
    public record Jobs(Integer leaseSec, Integer renewEverySec, Integer startJitterMaxSec) {

        public Jobs {
            positive(leaseSec, "sparta.jobs.lease-sec");
            positive(renewEverySec, "sparta.jobs.renew-every-sec");
            require(startJitterMaxSec, "sparta.jobs.start-jitter-max-sec");
            if (startJitterMaxSec < 0) {
                throw new IllegalArgumentException("sparta.jobs.start-jitter-max-sec must not be negative");
            }
            if (renewEverySec >= leaseSec) {
                throw new IllegalArgumentException("sparta.jobs.renew-every-sec must be less than sparta.jobs.lease-sec");
            }
        }

        public Duration lease() {
            return Duration.ofSeconds(leaseSec);
        }

        public Duration renewEvery() {
            return Duration.ofSeconds(renewEverySec);
        }

        public Duration startJitterMax() {
            return Duration.ofSeconds(startJitterMaxSec);
        }
    }

    /** shared.purge.*: batches, pause, daily time and time limit of every purge. */
    public record Purge(Integer batchSize, Integer pauseMs, String dailyCron, Integer maxRunMinutes) {

        public Purge {
            positive(batchSize, "sparta.purge.batch-size");
            require(pauseMs, "sparta.purge.pause-ms");
            if (pauseMs < 0) {
                throw new IllegalArgumentException("sparta.purge.pause-ms must not be negative");
            }
            require(dailyCron, "sparta.purge.daily-cron");
            positive(maxRunMinutes, "sparta.purge.max-run-minutes");
        }

        public Duration pause() {
            return Duration.ofMillis(pauseMs);
        }

        public Duration maxRun() {
            return Duration.ofMinutes(maxRunMinutes);
        }
    }

    /** The one shared.service.* setting jobs use (PLT-01): the statement timeout inside job transactions. */
    public record Service(Long jobStatementTimeoutMs) {

        public Service {
            positive(jobStatementTimeoutMs, "sparta.service.job-statement-timeout-ms");
        }

        public Duration jobStatementTimeout() {
            return Duration.ofMillis(jobStatementTimeoutMs);
        }
    }

    private static void require(Object value, String setting) {
        if (value == null) {
            throw new IllegalArgumentException("missing setting " + setting);
        }
    }

    private static void positive(Number value, String setting) {
        require(value, setting);
        if (value.longValue() <= 0) {
            throw new IllegalArgumentException(setting + " must be positive");
        }
    }
}
