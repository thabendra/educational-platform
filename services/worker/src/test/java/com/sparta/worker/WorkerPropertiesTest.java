package com.sparta.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** worker.*: one job per pod, a positive heartbeat, at least one attempt; else start-up stops naming the setting. */
class WorkerPropertiesTest {

    @Test
    void theCataloguesDefaultsAndTheEdgesAreKept() {
        assertThat(new WorkerProperties(1, 300, 3).visibilityHeartbeatSec()).isEqualTo(300);
        assertThat(new WorkerProperties(1, 1, 1).maxAttempts()).isEqualTo(1);
    }

    @Test
    void aConcurrencyOtherThanOneIsNamed() {
        for (Integer concurrency : new Integer[] {null, 0, 2}) {
            assertThatThrownBy(() -> new WorkerProperties(concurrency, 300, 3))
                    .hasMessageContaining("sparta.worker.concurrency");
        }
    }

    @Test
    void aWrongHeartbeatOrAttemptsIsNamed() {
        for (Integer heartbeat : new Integer[] {null, 0, -1}) {
            assertThatThrownBy(() -> new WorkerProperties(1, heartbeat, 3))
                    .hasMessageContaining("sparta.worker.visibility-heartbeat-sec");
        }
        for (Integer attempts : new Integer[] {null, 0}) {
            assertThatThrownBy(() -> new WorkerProperties(1, 300, attempts))
                    .hasMessageContaining("sparta.worker.max-attempts");
        }
    }
}
