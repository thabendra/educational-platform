package com.sparta.engagement.subscriptions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** The subscriptions' limit (ENG-07) and the fan-out's page (ENG-08) must be set and at least 1. */
class SubscriptionSettingsTest {

    @Test
    void theLimitIsAtLeastOne() {
        assertThat(new SubscriptionSettings(1000).max()).isEqualTo(1000);
        assertThatThrownBy(() -> new SubscriptionSettings(0)).hasMessageContaining("subscriptions.max");
        assertThatThrownBy(() -> new SubscriptionSettings(null)).hasMessageContaining("subscriptions.max");
    }

    @Test
    void theFanOutPageIsAtLeastOne() {
        assertThat(new SubscriberSettings(500).maxPageSize()).isEqualTo(500);
        assertThatThrownBy(() -> new SubscriberSettings(0)).hasMessageContaining("subscribers.max-page-size");
        assertThatThrownBy(() -> new SubscriberSettings(null)).hasMessageContaining("subscribers.max-page-size");
    }
}
