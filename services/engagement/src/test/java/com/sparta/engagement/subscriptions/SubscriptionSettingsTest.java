package com.sparta.engagement.subscriptions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** The subscriptions' limit must be set and at least 1 (ENG-07). */
class SubscriptionSettingsTest {

    @Test
    void theLimitIsAtLeastOne() {
        assertThat(new SubscriptionSettings(1000).max()).isEqualTo(1000);
        assertThatThrownBy(() -> new SubscriptionSettings(0)).hasMessageContaining("subscriptions.max");
        assertThatThrownBy(() -> new SubscriptionSettings(null)).hasMessageContaining("subscriptions.max");
    }
}
