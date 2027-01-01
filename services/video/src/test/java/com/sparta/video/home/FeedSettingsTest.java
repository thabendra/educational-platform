package com.sparta.video.home;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** The feed settings (VID-13): the catalogue's defaults pass, wrong values stop the start. */
class FeedSettingsTest {

    static FeedSettings.Feed feed() {
        return new FeedSettings.Feed(5, 10, 60, 3000, 50, 500);
    }

    @Test
    void theDefaultsPass() {
        FeedSettings settings = new FeedSettings(new FeedSettings.Home(12, 12), feed());
        assertThat(settings.home().pageSize()).isEqualTo(12);
        assertThat(settings.feed().redisKeepSec()).isEqualTo(60);
    }

    @Test
    void wrongValuesStopTheStart() {
        assertThatThrownBy(() -> new FeedSettings(null, feed())).hasMessageContaining("must be set");
        assertThatThrownBy(() -> new FeedSettings.Home(0, 12)).hasMessageContaining("page-size must be 1 to 24");
        assertThatThrownBy(() -> new FeedSettings.Home(25, 12)).hasMessageContaining("page-size must be 1 to 24");
        assertThatThrownBy(() -> new FeedSettings.Home(12, 0)).hasMessageContaining("subscriptions-max must be 1 to 24");
        assertThatThrownBy(() -> new FeedSettings.Home(12, null)).hasMessageContaining("subscriptions-max");
        assertThatThrownBy(() -> new FeedSettings.Feed(0, 10, 60, 3000, 50, 500)).hasMessageContaining("l1-cache-sec");
        assertThatThrownBy(() -> new FeedSettings.Feed(5, 60, 60, 3000, 50, 500))
                .hasMessageContaining("redis-fresh-sec must be below redis-keep-sec");
        assertThatThrownBy(() -> new FeedSettings.Feed(5, 10, 60, null, 50, 500)).hasMessageContaining("lock-ttl-ms");
        assertThatThrownBy(() -> new FeedSettings.Feed(5, 10, 60, 3000, 600, 500))
                .hasMessageContaining("wait-poll-ms must be at most wait-max-ms");
    }
}
