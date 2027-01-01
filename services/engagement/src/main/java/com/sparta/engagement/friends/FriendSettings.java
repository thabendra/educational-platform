package com.sparta.engagement.friends;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The friends' limits (ENG-03, §5.14), defaults in contracts/config/config-catalogue.yaml.
 *
 * @param max              the most friends one customer has (engagement.friends.max, 500, FR-FR-10)
 * @param pendingSentMax   the most requests one customer has waiting (engagement.friends.pending-sent-max, 50,
 *                         FR-FR-10, NFR-DI-06)
 * @param declinedWaitDays the days a declined sender waits before asking again (engagement.friends.declined-wait-days,
 *                         7, FR-FR-09)
 */
@ConfigurationProperties("sparta.engagement.friends")
public record FriendSettings(Integer max, Integer pendingSentMax, Integer declinedWaitDays) {

    public FriendSettings {
        if (max == null || max < 1) {
            throw new IllegalArgumentException("sparta.engagement.friends.max must be at least 1");
        }
        if (pendingSentMax == null || pendingSentMax < 1) {
            throw new IllegalArgumentException("sparta.engagement.friends.pending-sent-max must be at least 1");
        }
        if (declinedWaitDays == null || declinedWaitDays < 0) {
            throw new IllegalArgumentException("sparta.engagement.friends.declined-wait-days must be 0 or more");
        }
    }
}
