package com.sparta.video.history;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** The resume and History settings (VID-11). */
class HistorySettingsTest {

    static HistorySettings defaults() {
        return new HistorySettings(new HistorySettings.Watch(7), new HistorySettings.History(15));
    }

    @Test
    void wrongValuesStopTheStart() {
        assertThat(defaults().history().pageSize()).isEqualTo(15);
        assertThatThrownBy(() -> new HistorySettings.Watch(0)).hasMessageContaining("resume-retention-days");
        assertThatThrownBy(() -> new HistorySettings.Watch(null)).hasMessageContaining("resume-retention-days");
        assertThatThrownBy(() -> new HistorySettings.History(0)).hasMessageContaining("page-size must be 1 to 50");
        assertThatThrownBy(() -> new HistorySettings.History(51)).hasMessageContaining("page-size");
        assertThatThrownBy(() -> new HistorySettings(null, new HistorySettings.History(1)))
                .hasMessageContaining("must be set");
    }
}
