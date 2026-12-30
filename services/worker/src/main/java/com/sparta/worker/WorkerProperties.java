package com.sparta.worker;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The job settings of contracts/config/config-catalogue.yaml (worker.*, WRK-01). No value is written here: defaults
 * come from the catalogue, environment variables override them. A missing or wrong value stops start-up with a
 * message naming the setting.
 *
 * @param concurrency            jobs one pod works on at once: 1 (events.yaml: batch size 1, concurrency 1 per pod;
 *                               KEDA adds pods, PLT-11)
 * @param visibilityHeartbeatSec how often a job's message is hidden again while the job runs (300 s); it must be
 *                               shorter than the queue's visibility timeout, checked when the consumer starts
 * @param maxAttempts            receives a job gets before it is reported FAILED without processing (3)
 * @param s3                     the buckets (and WRK-05's parallel uploads)
 * @param ladder                 the renditions (WRK-02 reads the heights a file may have, WRK-03 encodes them)
 * @param thumbnail              the standard card image (WRK-04)
 * @param cmaf                   the segments and keyframes (WRK-03, A-16)
 * @param audio                  the one audio rendition (WRK-03, D-14)
 * @param encode                 FFmpeg's speed and its stall watchdog (WRK-03)
 */
@ConfigurationProperties("sparta.worker")
public record WorkerProperties(Integer concurrency, Integer visibilityHeartbeatSec, Integer maxAttempts, S3 s3,
        Ladder ladder, Thumbnail thumbnail, Cmaf cmaf, Audio audio, Encode encode) {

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
     * @param heights   the heights a video may have and the renditions made (1080, 720, 480, 360, 240; FR-PR-01,
     *                  BR-PR-02): a file of another height is RESOLUTION_NOT_ACCEPTED
     * @param videoKbps each height's video bitrate, in the same order (5000, 2800, 1400, 800, 400; WRK-03)
     */
    public record Ladder(List<Integer> heights, List<Integer> videoKbps) {

        public Ladder {
            if (heights == null || heights.isEmpty()) {
                throw new IllegalArgumentException("setting sparta.worker.ladder.heights is missing");
            }
            if (heights.stream().anyMatch(height -> height == null || height < 1)
                    || new HashSet<>(heights).size() != heights.size()) {
                throw new IllegalArgumentException("setting sparta.worker.ladder.heights must hold different "
                        + "positive heights, not " + heights);
            }
            if (videoKbps == null || videoKbps.size() != heights.size()
                    || videoKbps.stream().anyMatch(kbps -> kbps == null || kbps < 1)) {
                throw new IllegalArgumentException("setting sparta.worker.ladder.video-kbps must hold one positive "
                        + "bitrate per height of sparta.worker.ladder.heights, not " + videoKbps);
            }
            heights = List.copyOf(heights);
            videoKbps = List.copyOf(videoKbps);
        }

        /** The bitrate of one of {@link #heights}. */
        public int kbps(int height) {
            int index = heights.indexOf(height);
            if (index < 0) {
                throw new IllegalArgumentException("no ladder step of height " + height);
            }
            return videoKbps.get(index);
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

    /**
     * @param segmentSec  each segment's length (4 s): a whole number of keyframe intervals, so every segment starts on
     *                    a keyframe in every rendition
     * @param keyframeSec the forced keyframe interval (2 s), the same in every rendition (A-16)
     */
    public record Cmaf(Integer segmentSec, Integer keyframeSec) {

        public Cmaf {
            if (keyframeSec == null || keyframeSec < 1) {
                throw new IllegalArgumentException("setting sparta.worker.cmaf.keyframe-sec must be at least 1, not "
                        + keyframeSec);
            }
            if (segmentSec == null || segmentSec < keyframeSec || segmentSec % keyframeSec != 0) {
                throw new IllegalArgumentException("setting sparta.worker.cmaf.segment-sec must be a whole number of "
                        + "sparta.worker.cmaf.keyframe-sec (" + keyframeSec + "), not " + segmentSec);
            }
        }
    }

    /** @param bitrateKbps the AAC-LC stereo rendition's bitrate (128 kbps, D-14) */
    public record Audio(Integer bitrateKbps) {

        public Audio {
            if (bitrateKbps == null || bitrateKbps < 8) {
                throw new IllegalArgumentException("setting sparta.worker.audio.bitrate-kbps must be at least 8, not "
                        + bitrateKbps);
            }
        }
    }

    /**
     * @param preset          libx264's preset (veryfast): speed against quality per bit
     * @param stallTimeoutMin FFmpeg fails the try when it shows no progress for this long (10 min); there is no
     *                        overall limit (BR-PR-04)
     */
    public record Encode(String preset, Integer stallTimeoutMin) {

        /** libx264's presets, fastest first. */
        public static final List<String> PRESETS = List.of("ultrafast", "superfast", "veryfast", "faster", "fast",
                "medium", "slow", "slower", "veryslow", "placebo");

        public Encode {
            if (preset == null || !PRESETS.contains(preset)) {
                throw new IllegalArgumentException("setting sparta.worker.encode.preset must be one of " + PRESETS
                        + ", not " + preset);
            }
            if (stallTimeoutMin == null || stallTimeoutMin < 1) {
                throw new IllegalArgumentException("setting sparta.worker.encode.stall-timeout-min must be at least 1, "
                        + "not " + stallTimeoutMin);
            }
        }

        public Duration stallTimeout() {
            return Duration.ofMinutes(stallTimeoutMin);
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
        if (cmaf == null) {
            throw new IllegalArgumentException("settings sparta.worker.cmaf.* are missing");
        }
        if (audio == null) {
            throw new IllegalArgumentException("settings sparta.worker.audio.* are missing");
        }
        if (encode == null) {
            throw new IllegalArgumentException("settings sparta.worker.encode.* are missing");
        }
    }
}
