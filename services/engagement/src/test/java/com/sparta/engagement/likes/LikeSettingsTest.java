package com.sparta.engagement.likes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** The likes' settings must be set and at least 1 (ENG-09). */
class LikeSettingsTest {

    @Test
    void theUndoWindowAndThePurgeIntervalAreAtLeastOne() {
        assertThat(new LikeSettings(10, 60).undoSec()).isEqualTo(10);
        assertThatThrownBy(() -> new LikeSettings(0, 60)).hasMessageContaining("undo-sec");
        assertThatThrownBy(() -> new LikeSettings(null, 60)).hasMessageContaining("undo-sec");
        assertThatThrownBy(() -> new LikeSettings(10, 0)).hasMessageContaining("unliked-purge-interval-min");
    }

    @Test
    void thePurgeIntervalDividesAnHour() {
        for (int minutes : new int[] {1, 2, 15, 30, 60}) {
            assertThat(new LikeSettings(10, minutes).unlikedPurgeIntervalMin()).isEqualTo(minutes);
        }
        for (Integer minutes : new Integer[] {7, 45, 61, 90, -1, null}) {
            assertThatThrownBy(() -> new LikeSettings(10, minutes)).hasMessageContaining("must divide 60");
        }
    }
}
