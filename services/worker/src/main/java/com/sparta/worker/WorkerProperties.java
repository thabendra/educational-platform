package com.sparta.worker;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The job settings of contracts/config/config-catalogue.yaml (worker.*, WRK-01). No value is written here: defaults
 * come from the catalogue, environment variables override them. A missing or wrong value stops start-up with a
 * message naming the setting. The encode and thumbnail settings are read by their own specs (WRK-02 on).
 *
 * @param concurrency            jobs one pod works on at once: 1 (events.yaml: batch size 1, concurrency 1 per pod;
 *                               KEDA adds pods, PLT-11)
 * @param visibilityHeartbeatSec how often a job's message is hidden again while the job runs (300 s); it must be
 *                               shorter than the queue's visibility timeout, checked when the consumer starts
 * @param maxAttempts            receives a job gets before it is reported FAILED without processing (3)
 * @param s3                     the buckets (and WRK-05's parallel uploads)
 */
@ConfigurationProperties("sparta.worker")
public record WorkerProperties(Integer concurrency, Integer visibilityHeartbeatSec, Integer maxAttempts, S3 s3) {

    /**
     * @param rawBucket    the uploads: sparta-raw on kind, sparta-raw-&lt;account id&gt; on AWS (PLT-10)
     * @param mediaBucket  the streams: sparta-media on kind, sparta-media-&lt;account id&gt; on AWS
     * @param parallelPuts uploads at once (WRK-05)
     */
    public record S3(String rawBucket, String mediaBucket, Integer parallelPuts) {

        public S3 {
            if (rawBucket == null || rawBucket.isBlank()) {
                throw new IllegalArgumentException("setting sparta.worker.s3.raw-bucket is missing");
            }
            if (mediaBucket == null || mediaBucket.isBlank()) {
                throw new IllegalArgumentException("setting sparta.worker.s3.media-bucket is missing");
            }
            if (parallelPuts == null || parallelPuts < 1) {
                throw new IllegalArgumentException("setting sparta.worker.s3.parallel-puts must be at least 1, not "
                        + parallelPuts);
            }
        }
    }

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
        if (s3 == null) {
            throw new IllegalArgumentException("settings sparta.worker.s3.* are missing");
        }
    }
}
