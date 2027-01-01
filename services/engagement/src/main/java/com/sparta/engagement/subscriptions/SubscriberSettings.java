package com.sparta.engagement.subscriptions;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The fan-out's page (ENG-08, §8.7), its default in contracts/config/config-catalogue.yaml.
 *
 * @param maxPageSize the default and the most subscriber ids one ListSubscribers page holds
 *                    (engagement.subscribers.max-page-size, 500)
 */
@ConfigurationProperties("sparta.engagement.subscribers")
public record SubscriberSettings(Integer maxPageSize) {

    public SubscriberSettings {
        if (maxPageSize == null || maxPageSize < 1) {
            throw new IllegalArgumentException("sparta.engagement.subscribers.max-page-size must be at least 1");
        }
    }
}
