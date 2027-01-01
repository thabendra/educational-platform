package com.sparta.engagement.subscriptions;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The subscriptions' limit (ENG-07, §5.13), its default in contracts/config/config-catalogue.yaml.
 *
 * @param max the most channels one customer follows (engagement.subscriptions.max, 1,000, FR-SB-06, NFR-DI-06)
 */
@ConfigurationProperties("sparta.engagement.subscriptions")
public record SubscriptionSettings(Integer max) {

    public SubscriptionSettings {
        if (max == null || max < 1) {
            throw new IllegalArgumentException("sparta.engagement.subscriptions.max must be at least 1");
        }
    }
}
