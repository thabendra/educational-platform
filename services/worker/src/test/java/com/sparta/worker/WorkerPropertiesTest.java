package com.sparta.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * worker.*: one job per pod, a positive heartbeat, at least one attempt, both buckets, the ladder's heights and
 * bitrates, the thumbnail's size and quality, the segments and keyframes, the audio bitrate, the preset and the
 * stall timeout; else start-up stops naming the setting.
 */
class WorkerPropertiesTest {

    static final WorkerProperties.S3 BUCKETS = new WorkerProperties.S3("sparta-raw", "sparta-media", 32);
    static final WorkerProperties.Thumbnail THUMBNAIL = new WorkerProperties.Thumbnail(1280, 85);
    static final WorkerProperties.Ladder LADDER = new WorkerProperties.Ladder(List.of(1080, 720, 480, 360, 240),
            List.of(5000, 2800, 1400, 800, 400));
    static final WorkerProperties.Cmaf CMAF = new WorkerProperties.Cmaf(4, 2);
    static final WorkerProperties.Audio AUDIO = new WorkerProperties.Audio(128);
    static final WorkerProperties.Encode ENCODE = new WorkerProperties.Encode("veryfast", 10);

    @Test
    void theCataloguesDefaultsAndTheEdgesAreKept() {
        assertThat(settings(1, 300, 3).visibilityHeartbeatSec()).isEqualTo(300);
        assertThat(settings(1, 1, 1).maxAttempts()).isEqualTo(1);
        assertThat(new WorkerProperties.S3("sparta-raw-123456789012", "sparta-media-123456789012", 1).rawBucket())
                .isEqualTo("sparta-raw-123456789012");
    }

    @Test
    void aConcurrencyOtherThanOneIsNamed() {
        for (Integer concurrency : new Integer[] {null, 0, 2}) {
            assertThatThrownBy(() -> settings(concurrency, 300, 3)).hasMessageContaining("sparta.worker.concurrency");
        }
    }

    @Test
    void aWrongHeartbeatOrAttemptsIsNamed() {
        for (Integer heartbeat : new Integer[] {null, 0, -1}) {
            assertThatThrownBy(() -> settings(1, heartbeat, 3))
                    .hasMessageContaining("sparta.worker.visibility-heartbeat-sec");
        }
        for (Integer attempts : new Integer[] {null, 0}) {
            assertThatThrownBy(() -> settings(1, 300, attempts)).hasMessageContaining("sparta.worker.max-attempts");
        }
    }

    @Test
    void missingBucketsAreNamed() {
        assertThatThrownBy(() -> new WorkerProperties(1, 300, 3, null, LADDER, THUMBNAIL, CMAF, AUDIO, ENCODE))
                .hasMessageContaining("sparta.worker.s3");
        for (String bucket : new String[] {null, "", " "}) {
            assertThatThrownBy(() -> new WorkerProperties.S3(bucket, "sparta-media", 32))
                    .hasMessageContaining("sparta.worker.s3.raw-bucket");
            assertThatThrownBy(() -> new WorkerProperties.S3("sparta-raw", bucket, 32))
                    .hasMessageContaining("sparta.worker.s3.media-bucket");
        }
        for (Integer puts : new Integer[] {null, 0}) {
            assertThatThrownBy(() -> new WorkerProperties.S3("sparta-raw", "sparta-media", puts))
                    .hasMessageContaining("sparta.worker.s3.parallel-puts");
        }
    }

    @Test
    void theLaddersHeightsAreKeptInOrderAndWrongOnesAreNamed() {
        assertThat(new WorkerProperties.Ladder(List.of(720, 1080), List.of(2800, 5000)).heights())
                .containsExactly(720, 1080);
        assertThat(new WorkerProperties.Ladder(List.of(1080), List.of(5000)).heights()).containsExactly(1080);
        assertThatThrownBy(() -> new WorkerProperties(1, 300, 3, BUCKETS, null, THUMBNAIL, CMAF, AUDIO, ENCODE))
                .hasMessageContaining("sparta.worker.ladder");
        for (List<Integer> heights : List.of(List.<Integer>of(), List.of(0), List.of(720, -1), List.of(720, 720),
                Arrays.asList(720, null))) {
            assertThatThrownBy(() -> new WorkerProperties.Ladder(heights, List.of(1, 1)))
                    .hasMessageContaining("sparta.worker.ladder.heights");
        }
        assertThatThrownBy(() -> new WorkerProperties.Ladder(null, List.of(1)))
                .hasMessageContaining("sparta.worker.ladder.heights");
    }

    @Test
    void eachHeightHasItsOwnBitrate_aMissingOrWrongOneIsNamed() {
        assertThat(LADDER.kbps(1080)).isEqualTo(5000);
        assertThat(LADDER.kbps(240)).isEqualTo(400);
        assertThatThrownBy(() -> LADDER.kbps(144)).hasMessageContaining("144");
        for (List<Integer> kbps : List.of(List.of(5000), List.of(5000, 2800, 1400, 800, 400, 200),
                List.of(5000, 2800, 1400, 800, 0), Arrays.asList(5000, 2800, null, 800, 400))) {
            assertThatThrownBy(() -> new WorkerProperties.Ladder(List.of(1080, 720, 480, 360, 240), kbps))
                    .hasMessageContaining("sparta.worker.ladder.video-kbps");
        }
        assertThatThrownBy(() -> new WorkerProperties.Ladder(List.of(1080), null))
                .hasMessageContaining("sparta.worker.ladder.video-kbps");
    }

    @Test
    void theThumbnailsBoxIsSixteenByNineAndWrongValuesAreNamed() {
        assertThat(THUMBNAIL.height()).isEqualTo(720);
        assertThat(new WorkerProperties.Thumbnail(16, 1).height()).isEqualTo(9);
        assertThat(new WorkerProperties.Thumbnail(640, 100).jpegQuality()).isEqualTo(100);
        assertThatThrownBy(() -> new WorkerProperties(1, 300, 3, BUCKETS, LADDER, null, CMAF, AUDIO, ENCODE))
                .hasMessageContaining("sparta.worker.thumbnail");
        for (Integer width : new Integer[] {null, 0, 15}) {
            assertThatThrownBy(() -> new WorkerProperties.Thumbnail(width, 85))
                    .hasMessageContaining("sparta.worker.thumbnail.width");
        }
        for (Integer quality : new Integer[] {null, 0, 101}) {
            assertThatThrownBy(() -> new WorkerProperties.Thumbnail(1280, quality))
                    .hasMessageContaining("sparta.worker.thumbnail.jpeg-quality");
        }
    }

    @Test
    void aSegmentIsAWholeNumberOfKeyframeIntervals() {
        assertThat(new WorkerProperties.Cmaf(6, 2).segmentSec()).isEqualTo(6);
        assertThat(new WorkerProperties.Cmaf(2, 2).keyframeSec()).isEqualTo(2);
        assertThatThrownBy(() -> new WorkerProperties(1, 300, 3, BUCKETS, LADDER, THUMBNAIL, null, AUDIO, ENCODE))
                .hasMessageContaining("sparta.worker.cmaf");
        for (Integer keyframe : new Integer[] {null, 0}) {
            assertThatThrownBy(() -> new WorkerProperties.Cmaf(4, keyframe))
                    .hasMessageContaining("sparta.worker.cmaf.keyframe-sec");
        }
        for (Integer segment : new Integer[] {null, 1, 3, 5}) {
            assertThatThrownBy(() -> new WorkerProperties.Cmaf(segment, 2))
                    .hasMessageContaining("sparta.worker.cmaf.segment-sec");
        }
    }

    @Test
    void theAudioBitrateThePresetAndTheStallTimeoutAreChecked() {
        assertThat(ENCODE.stallTimeout()).isEqualTo(Duration.ofMinutes(10));
        assertThat(new WorkerProperties.Encode("medium", 1).preset()).isEqualTo("medium");
        assertThatThrownBy(() -> new WorkerProperties(1, 300, 3, BUCKETS, LADDER, THUMBNAIL, CMAF, null, ENCODE))
                .hasMessageContaining("sparta.worker.audio");
        assertThatThrownBy(() -> new WorkerProperties(1, 300, 3, BUCKETS, LADDER, THUMBNAIL, CMAF, AUDIO, null))
                .hasMessageContaining("sparta.worker.encode");
        for (Integer kbps : new Integer[] {null, 0, 7}) {
            assertThatThrownBy(() -> new WorkerProperties.Audio(kbps))
                    .hasMessageContaining("sparta.worker.audio.bitrate-kbps");
        }
        for (String preset : new String[] {null, "", "VeryFast", "quick"}) {
            assertThatThrownBy(() -> new WorkerProperties.Encode(preset, 10))
                    .hasMessageContaining("sparta.worker.encode.preset");
        }
        for (Integer minutes : new Integer[] {null, 0}) {
            assertThatThrownBy(() -> new WorkerProperties.Encode("veryfast", minutes))
                    .hasMessageContaining("sparta.worker.encode.stall-timeout-min");
        }
    }

    private static WorkerProperties settings(Integer concurrency, Integer heartbeat, Integer attempts) {
        return new WorkerProperties(concurrency, heartbeat, attempts, BUCKETS, LADDER, THUMBNAIL, CMAF, AUDIO, ENCODE);
    }
}
