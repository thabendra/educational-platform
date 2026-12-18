package com.sparta.platform.listener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import org.junit.jupiter.api.Test;

/** The shared.listener.* settings: a wrong value stops start-up naming the setting. */
class ListenerPropertiesTest {

    @Test
    void theCatalogueDefaultsAreAccepted() {
        var settings = new ListenerProperties(20, 10, 5, 45, 15, 10);
        assertThat(settings.waitTime()).isEqualTo(Duration.ofSeconds(20));
        assertThat(settings.handlerTimeout()).isEqualTo(Duration.ofSeconds(45));
        assertThat(settings.stopTimeout()).isEqualTo(Duration.ofSeconds(15));
        assertThat(settings.pauseOnFailure()).isEqualTo(Duration.ofSeconds(10));
    }

    @Test
    void aMissingSettingIsNamed() {
        assertThatThrownBy(() -> new ListenerProperties(20, 10, 5, null, 15, 10))
                .hasMessage("missing setting sparta.listener.handler-timeout-sec");
    }

    @Test
    void sqsLimitsAreKept() {
        assertThatThrownBy(() -> new ListenerProperties(21, 10, 5, 45, 15, 10))
                .hasMessageContaining("sparta.listener.wait-time-sec must be between 0 and 20");
        assertThatThrownBy(() -> new ListenerProperties(20, 11, 5, 45, 15, 10))
                .hasMessageContaining("sparta.listener.batch-size must be between 1 and 10");
        assertThatThrownBy(() -> new ListenerProperties(20, 10, 0, 45, 15, 10))
                .hasMessageContaining("sparta.listener.concurrency");
    }
}
