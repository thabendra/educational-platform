package com.sparta.video.stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;

/** The stream settings' checks (VID-10). */
class StreamSettingsTest {

    static final Path FILE = Path.of("key.json");

    @Test
    void theDomainIsStrippedOrNone() {
        assertThat(new StreamSettings.Stream(60, 40, " sparta.example ", FILE).cookieDomain()).isEqualTo("sparta.example");
        assertThat(new StreamSettings.Stream(60, 40, "", FILE).cookieDomain()).isNull();
        assertThat(new StreamSettings.Stream(60, 40, null, FILE).cookieDomain()).isNull();
    }

    @Test
    void wrongValuesStopTheStart() {
        assertThatThrownBy(() -> new StreamSettings.Stream(0, 40, null, FILE)).hasMessageContaining("cookie-ttl-sec");
        assertThatThrownBy(() -> new StreamSettings.Stream(60, 60, null, FILE))
                .hasMessageContaining("less than cookie-ttl-sec");
        assertThatThrownBy(() -> new StreamSettings.Stream(60, 0, null, FILE)).hasMessageContaining("renew-after-sec");
        assertThatThrownBy(() -> new StreamSettings.Stream(60, null, null, FILE)).hasMessageContaining("renew-after");
        assertThatThrownBy(() -> new StreamSettings.Stream(60, 40, "https://sparta.example", FILE))
                .hasMessageContaining("cookie-domain must be a domain name");
        assertThatThrownBy(() -> new StreamSettings.Stream(60, 40, ".sparta.example", FILE))
                .hasMessageContaining("cookie-domain");
        assertThatThrownBy(() -> new StreamSettings.Stream(60, 40, null, null)).hasMessageContaining("key-file");
        assertThatThrownBy(() -> new StreamSettings.Stream(60, 40, null, Path.of(""))).hasMessageContaining("key-file");
        assertThatThrownBy(() -> new StreamSettings.Secrets(0)).hasMessageContaining("refresh-sec");
        assertThatThrownBy(() -> new StreamSettings(null, new StreamSettings.Secrets(1)))
                .hasMessageContaining("must be set");
    }
}
