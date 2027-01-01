package com.sparta.engagement.shares;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Sharing a video (ENG-12), the default in contracts/config/config-catalogue.yaml.
 *
 * @param maxFriends the most friends one share may name (engagement.share.max-friends, 20)
 */
@ConfigurationProperties("sparta.engagement.share")
public record ShareSettings(Integer maxFriends) {

    public ShareSettings {
        if (maxFriends == null || maxFriends < 1) {
            throw new IllegalArgumentException("sparta.engagement.share.max-friends must be at least 1");
        }
    }
}
