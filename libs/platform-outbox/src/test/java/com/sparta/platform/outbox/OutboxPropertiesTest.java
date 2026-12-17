package com.sparta.platform.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import org.junit.jupiter.api.Test;

/** The shared.outbox.* settings: a wrong value stops start-up naming the setting. */
class OutboxPropertiesTest {

    /** The catalogue's defaults. */
    static OutboxProperties defaults() {
        return new OutboxProperties(200, 100, 2000, 30, 5000, 60, 65536, 7);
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
        assertThatThrownBy(() -> new OutboxProperties(200, 100, 2000, 30, 5000, 60, null, 7))
                .hasMessage("missing setting sparta.outbox.max-payload-bytes");
    }

    @Test
    void aZeroSettingIsNamed() {
        assertThatThrownBy(() -> new OutboxProperties(200, 0, 2000, 30, 5000, 60, 65536, 7))
                .hasMessage("sparta.outbox.batch-size must be positive");
    }

    @Test
    void aSendMustEndBeforeItsRowsLeaseDoes() {
        assertThatThrownBy(() -> new OutboxProperties(200, 100, 30000, 30, 5000, 60, 65536, 7))
                .hasMessage("sparta.outbox.publish-timeout-ms must be less than sparta.outbox.lease-sec");
    }
}
