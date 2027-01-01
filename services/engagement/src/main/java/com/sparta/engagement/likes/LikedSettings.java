package com.sparta.engagement.likes;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The Liked list's page (ENG-10, FR-LK-01), its default in contracts/config/config-catalogue.yaml.
 *
 * @param pageSize the videos of a page when none is asked (engagement.liked.page-size, 12); the most is
 *                 engagement.list.max-page-size (50)
 */
@ConfigurationProperties("sparta.engagement.liked")
public record LikedSettings(Integer pageSize) {

    public LikedSettings {
        if (pageSize == null || pageSize < 1) {
            throw new IllegalArgumentException("sparta.engagement.liked.page-size must be at least 1");
        }
    }
}
