package com.sparta.worker;

import java.util.HashSet;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The job settings of contracts/config/config-catalogue.yaml (worker.*, WRK-01). No value is written here: defaults
 * come from the catalogue, environment variables override them. A missing or wrong value stops start-up with a
 * message naming the setting. The encode settings are read by their own specs (WRK-03 on).
 *
 * @param concurrency            jobs one pod works on at once: 1 (events.yaml: batch size 1, concurrency 1 per pod;
 *                               KEDA adds pods, PLT-11)
 * @param visibilityHeartbeatSec how often a job's message is hidden again while the job runs (300 s); it must be
 *                               shorter than the queue's visibility timeout, checked when the consumer starts
 * @param maxAttempts            receives a job gets before it is reported FAILED without processing (3)
 * @param s3                     the buckets (and WRK-05's parallel uploads)
 * @param ladder                 the renditions (WRK-02 reads the heights a file may have)
 * @param thumbnail              the standard card image (WRK-04)
 */
@ConfigurationProperties("sparta.worker")
public record WorkerProperties(Integer concurrency, Integer visibilityHeartbeatSec, Integer maxAttempts, S3 s3,
        Ladder ladder, Thumbnail thumbnail) {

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

    /**
     * @param heights the heights a video may have and the renditions made (1080, 720, 480, 360, 240; FR-PR-01,
     *                BR-PR-02): a file of another height is RESOLUTION_NOT_ACCEPTED
     */
    public record Ladder(List<Integer> heights) {

        public Ladder {
            if (heights == null || heights.isEmpty()) {
                throw new IllegalArgumentException("setting sparta.worker.ladder.heights is missing");
            }
            if (heights.stream().anyMatch(height -> height == null || height < 1)
                    || new HashSet<>(heights).size() != heights.size()) {
                throw new IllegalArgumentException("setting sparta.worker.ladder.heights must hold different "
                        + "positive heights, not " + heights);
            }
            heights = List.copyOf(heights);
        }
    }

    /**
     * @param width       the card image fits within width × width·9/16 (1280 × 720), never scaled up
     * @param jpegQuality its JPG quality, 1 to 100 (85)
     */
    public record Thumbnail(Integer width, Integer jpegQuality) {

        public Thumbnail {
            if (width == null || width < 16) {
                throw new IllegalArgumentException("setting sparta.worker.thumbnail.width must be at least 16, not "
                        + width);
            }
            if (jpegQuality == null || jpegQuality < 1 || jpegQuality > 100) {
                throw new IllegalArgumentException("setting sparta.worker.thumbnail.jpeg-quality must be 1 to 100, "
                        + "not " + jpegQuality);
            }
        }

        /** The box's height: 16:9, like the player (1280 → 720). */
        public int height() {
            return width * 9 / 16;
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
        if (ladder == null) {
            throw new IllegalArgumentException("settings sparta.worker.ladder.* are missing");
        }
        if (thumbnail == null) {
            throw new IllegalArgumentException("settings sparta.worker.thumbnail.* are missing");
        }
    }
}
