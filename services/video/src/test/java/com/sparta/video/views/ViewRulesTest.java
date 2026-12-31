package com.sparta.video.views;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import com.sparta.video.views.ViewStore.Locked;

/** The checks of a view report (VID-12): three quarters, and no more playback than time has passed. */
class ViewRulesTest {

    static final Instant NOW = Instant.parse("2026-12-31T10:00:00Z");

    @Test
    void exactlyThreeQuartersCounts_oneSecondLessDoesNot() {
        assertThat(ViewService.enough(1800, 2400, 0.75)).isTrue();
        assertThat(ViewService.enough(1799, 2400, 0.75)).isFalse();
        assertThat(ViewService.enough(2656, 3541, 0.75)).as("2655.75 rounds up").isTrue();
        assertThat(ViewService.enough(2655, 3541, 0.75)).isFalse();
    }

    @Test
    void theTimeSinceTheLaterOfTheStartAndTheLastSave_plus5s() {
        Instant start = NOW.minusSeconds(1800);
        Locked noRow = new Locked(0, null, NOW);
        assertThat(ViewService.inTime(1805, noRow, start)).isTrue();
        assertThat(ViewService.inTime(1806, noRow, start)).isFalse();

        Locked saved10sAgo = new Locked(1000, NOW.minusSeconds(10), NOW);
        assertThat(ViewService.inTime(1015, saved10sAgo, start)).as("1000 + 10 + 5").isTrue();
        assertThat(ViewService.inTime(1016, saved10sAgo, start)).isFalse();

        Locked savedBeforeTheStart = new Locked(500, NOW.minusSeconds(86_400), NOW);
        assertThat(ViewService.inTime(2305, savedBeforeTheStart, start)).as("500 + 1800 + 5").isTrue();
        assertThat(ViewService.inTime(2306, savedBeforeTheStart, start)).isFalse();

        Locked clockAhead = new Locked(0, null, NOW.minusSeconds(60));
        assertThat(ViewService.inTime(0, clockAhead, NOW)).as("a start in the future allows nothing").isTrue();
        assertThat(ViewService.inTime(1, clockAhead, NOW)).isFalse();
    }

    @Test
    void wrongSettingsStopTheStart() {
        assertThat(new ViewSettings(new ViewSettings.Views(0.75, 24)).views().windowHours()).isEqualTo(24);
        assertThatThrownBy(() -> new ViewSettings.Views(0.0, 24)).hasMessageContaining("threshold");
        assertThatThrownBy(() -> new ViewSettings.Views(1.5, 24)).hasMessageContaining("threshold");
        assertThatThrownBy(() -> new ViewSettings.Views(null, 24)).hasMessageContaining("threshold");
        assertThatThrownBy(() -> new ViewSettings.Views(0.75, 0)).hasMessageContaining("window-hours");
        assertThatThrownBy(() -> new ViewSettings(null)).hasMessageContaining("must be set");
    }
}
