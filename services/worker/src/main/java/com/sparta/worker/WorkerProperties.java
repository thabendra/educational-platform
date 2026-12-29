package com.sparta.worker;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The job settings of contracts/config/config-catalogue.yaml (worker.*, WRK-01). No value is written here: defaults
 * come from the catalogue, environment variables override them. A missing or wrong value stops start-up with a
 * message naming the setting. The encode, thumbnail and upload settings are read by their own specs (WRK-02 on).
 *
 * @param concurrency            jobs one pod works on at once: 1 (events.yaml: batch size 1, concurrency 1 per pod;
 *                               KEDA adds pods, PLT-11)
 * @param visibilityHeartbeatSec how often a job's message is hidden again while the job runs (300 s); it must be
 *                               shorter than the queue's visibility timeout, checked when the consumer starts
 * @param maxAttempts            receives a job gets before it is reported FAILED without processing (3)
 */
@ConfigurationProperties("sparta.worker")
public record WorkerProperties(Integer concurrency, Integer visibilityHeartbeatSec, Integer maxAttempts) {

    public WorkerProperties {
        if (concurrency == null || concurrency != 1) {
            throw new IllegalArgumentException("setting sparta.worker.concurrency must be 1 (one job per pod, "
                    + "events.yaml; more work means more pods), not " + concurrency);
        }
        if (visibilityHeartbeatSec == null || visibilityHeartbeatSec < 1) {
            throw new IllegalArgumentException("setting sparta.worker.visibility-heartbeat-sec must be a positive "
                    + "number, not " + visibilityHeartbeatSec);
        }
        if (maxAttempts == null || maxAttempts < 1) {
            throw new IllegalArgumentException("setting sparta.worker.max-attempts must be at least 1, not "
                    + maxAttempts);
        }
    }
}
