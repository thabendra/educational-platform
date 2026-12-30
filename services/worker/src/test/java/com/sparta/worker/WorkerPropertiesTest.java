package com.sparta.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * worker.*: one job per pod, a positive heartbeat, at least one attempt, both buckets, the ladder's heights; else
 * start-up stops naming the setting.
 */
class WorkerPropertiesTest {

    static final WorkerProperties.S3 BUCKETS = new WorkerProperties.S3("sparta-raw", "sparta-media", 32);
    static final WorkerProperties.Ladder LADDER = new WorkerProperties.Ladder(List.of(1080, 720, 480, 360, 240));

    @Test
    void theCataloguesDefaultsAndTheEdgesAreKept() {
        assertThat(new WorkerProperties(1, 300, 3, BUCKETS, LADDER).visibilityHeartbeatSec()).isEqualTo(300);
        assertThat(new WorkerProperties(1, 1, 1, BUCKETS, LADDER).maxAttempts()).isEqualTo(1);
        assertThat(new WorkerProperties.S3("sparta-raw-123456789012", "sparta-media-123456789012", 1).rawBucket())
                .isEqualTo("sparta-raw-123456789012");
    }

    @Test
    void aConcurrencyOtherThanOneIsNamed() {
        for (Integer concurrency : new Integer[] {null, 0, 2}) {
            assertThatThrownBy(() -> new WorkerProperties(concurrency, 300, 3, BUCKETS, LADDER))
                    .hasMessageContaining("sparta.worker.concurrency");
        }
    }

    @Test
    void aWrongHeartbeatOrAttemptsIsNamed() {
        for (Integer heartbeat : new Integer[] {null, 0, -1}) {
            assertThatThrownBy(() -> new WorkerProperties(1, heartbeat, 3, BUCKETS, LADDER))
                    .hasMessageContaining("sparta.worker.visibility-heartbeat-sec");
        }
        for (Integer attempts : new Integer[] {null, 0}) {
            assertThatThrownBy(() -> new WorkerProperties(1, 300, attempts, BUCKETS, LADDER))
                    .hasMessageContaining("sparta.worker.max-attempts");
        }
    }

    @Test
    void missingBucketsAreNamed() {
        assertThatThrownBy(() -> new WorkerProperties(1, 300, 3, null, LADDER)).hasMessageContaining("sparta.worker.s3");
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
        assertThat(new WorkerProperties.Ladder(List.of(720, 1080)).heights()).containsExactly(720, 1080);
        assertThat(new WorkerProperties.Ladder(List.of(1080)).heights()).containsExactly(1080);
        assertThatThrownBy(() -> new WorkerProperties(1, 300, 3, BUCKETS, null))
                .hasMessageContaining("sparta.worker.ladder");
        for (List<Integer> heights : List.of(List.<Integer>of(), List.of(0), List.of(720, -1), List.of(720, 720),
                Arrays.asList(720, null))) {
            assertThatThrownBy(() -> new WorkerProperties.Ladder(heights))
                    .hasMessageContaining("sparta.worker.ladder.heights");
        }
        assertThatThrownBy(() -> new WorkerProperties.Ladder(null))
                .hasMessageContaining("sparta.worker.ladder.heights");
    }
}
