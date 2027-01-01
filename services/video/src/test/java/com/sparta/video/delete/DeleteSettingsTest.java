package com.sparta.video.delete;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

/** The delete job's settings (VID-16): the catalogue's defaults pass, wrong values stop the start. */
class DeleteSettingsTest {

    @Test
    void theDefaults_andTheWaitAfterEachTry() {
        DeleteSettings.Delete delete = new DeleteSettings(new DeleteSettings.Delete(3, 10, List.of(60, 300))).delete();
        assertThat(delete.backoffAfter(1)).isEqualTo(60);
        assertThat(delete.backoffAfter(2)).isEqualTo(300);
        assertThat(delete.backoffAfter(3)).as("past the list: its last").isEqualTo(300);
        assertThat(delete.jobCron()).isEqualTo("*/10 * * * * *");
        assertThat(new DeleteSettings.Delete(3, 60, List.of(60, 300)).jobCron()).isEqualTo("0 * * * * *");
    }

    @Test
    void wrongValuesStopTheStart() {
        assertThatThrownBy(() -> new DeleteSettings(null)).hasMessageContaining("must be set");
        assertThatThrownBy(() -> new DeleteSettings.Delete(4, 10, List.of(60, 300, 900)))
                .hasMessageContaining("max-attempts must be 1 to 3");
        assertThatThrownBy(() -> new DeleteSettings.Delete(0, 10, List.of())).hasMessageContaining("max-attempts");
        assertThatThrownBy(() -> new DeleteSettings.Delete(3, 0, List.of(60, 300)))
                .hasMessageContaining("job-interval-sec");
        assertThatThrownBy(() -> new DeleteSettings.Delete(3, 7, List.of(60, 300)))
                .hasMessageContaining("job-interval-sec must divide 60");
        assertThatThrownBy(() -> new DeleteSettings.Delete(3, 10, List.of(60))).hasMessageContaining("retry-backoff-sec");
        assertThatThrownBy(() -> new DeleteSettings.Delete(3, 10, List.of(60, 0))).hasMessageContaining("retry-backoff-sec");
        assertThat(new DeleteSettings.Delete(1, 10, List.of()).maxAttempts()).isEqualTo(1);
    }
}
