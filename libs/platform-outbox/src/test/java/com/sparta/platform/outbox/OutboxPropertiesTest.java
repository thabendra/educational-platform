package com.sparta.platform.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

/** The shared.outbox.* settings: a wrong value stops start-up naming the setting. */
class OutboxPropertiesTest {

    /** The catalogue's defaults. */
    static OutboxProperties defaults() {
        return new OutboxProperties(200, 100, 2000, 30, 5000, 60, 65536, 7, List.of(1, 5, 30, 60), 24);
    }

    @Test
    void theCatalogueDefaultsAreAccepted() {
        OutboxProperties settings = defaults();
        assertThat(settings.pollInterval()).isEqualTo(Duration.ofMillis(200));
        assertThat(settings.lease()).isEqualTo(Duration.ofSeconds(30));
        assertThat(settings.retryBackoffMax()).isEqualTo(Duration.ofSeconds(5));
        assertThat(settings.publishedRetention()).isEqualTo(Duration.ofDays(7));
    }

    @Test
    void aMissingSettingIsNamed() {
        assertThatThrownBy(() -> new OutboxProperties(200, 100, 2000, 30, 5000, 60, null, 7, List.of(1, 5, 30, 60), 24))
                .hasMessage("missing setting sparta.outbox.max-payload-bytes");
    }

    @Test
    void aZeroSettingIsNamed() {
        assertThatThrownBy(() -> new OutboxProperties(200, 0, 2000, 30, 5000, 60, 65536, 7, List.of(1, 5, 30, 60), 24))
                .hasMessage("sparta.outbox.batch-size must be positive");
    }

    @Test
    void emailsWaitOneFiveAndThirtyMinutesThenHourlyAndAreGivenUpAfter24Hours() {          // §5.6
        OutboxProperties settings = defaults();
        assertThat(IntStream.rangeClosed(0, 6).mapToObj(settings::emailRetryAfter).map(Duration::toMinutes))
                .containsExactly(1L, 5L, 30L, 60L, 60L, 60L, 60L);
        assertThat(settings.emailRetryAfter(500)).isEqualTo(Duration.ofHours(1));
        assertThat(settings.emailGiveUp()).isEqualTo(Duration.ofHours(24));
    }

    @Test
    void aMissingOrWrongEmailRetryPlanIsNamed() {
        assertThatThrownBy(() -> new OutboxProperties(200, 100, 2000, 30, 5000, 60, 65536, 7, List.of(), 24))
                .hasMessage("missing setting sparta.outbox.email-retry-minutes");
        assertThatThrownBy(() -> new OutboxProperties(200, 100, 2000, 30, 5000, 60, 65536, 7, List.of(1, 0), 24))
                .hasMessage("sparta.outbox.email-retry-minutes must be positive");
        assertThatThrownBy(() -> new OutboxProperties(200, 100, 2000, 30, 5000, 60, 65536, 7, List.of(1), null))
                .hasMessage("missing setting sparta.outbox.email-give-up-hours");
    }

    @Test
    void aSendMustEndBeforeItsRowsLeaseDoes() {
        assertThatThrownBy(() -> new OutboxProperties(200, 100, 30000, 30, 5000, 60, 65536, 7, List.of(1, 5, 30, 60), 24))
                .hasMessage("sparta.outbox.publish-timeout-ms must be less than sparta.outbox.lease-sec");
    }
}
