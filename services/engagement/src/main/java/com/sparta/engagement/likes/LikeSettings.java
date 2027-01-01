package com.sparta.engagement.likes;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The likes' settings (ENG-09, §5.13), defaults in contracts/config/config-catalogue.yaml.
 *
 * @param undoSec                the seconds after an unlike in which a like is an Undo, keeping liked_at
 *                               (engagement.likes.undo-sec, 10, FR-LK-02, CR-22)
 * @param unlikedPurgeIntervalMin the minutes between purges of unliked rows (engagement.likes.unliked-purge-interval-min,
 *                               60, §8.12)
 */
@ConfigurationProperties("sparta.engagement.likes")
public record LikeSettings(Integer undoSec, Integer unlikedPurgeIntervalMin) {

    public LikeSettings {
        if (undoSec == null || undoSec < 1) {
            throw new IllegalArgumentException("sparta.engagement.likes.undo-sec must be at least 1");
        }
        if (unlikedPurgeIntervalMin == null || unlikedPurgeIntervalMin < 1) {
            throw new IllegalArgumentException("sparta.engagement.likes.unliked-purge-interval-min must be at least 1");
        }
    }
}
