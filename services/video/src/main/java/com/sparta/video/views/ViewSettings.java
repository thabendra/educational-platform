package com.sparta.video.views;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The view counting settings (VID-12), defaults in contracts/config/config-catalogue.yaml.
 *
 * @param views the share of the duration that must really be played (0.75) and the window of one view (24 h)
 */
@ConfigurationProperties("sparta.video")
public record ViewSettings(Views views) {

    public ViewSettings {
        if (views == null) {
            throw new IllegalArgumentException("sparta.video.views must be set");
        }
    }

    public record Views(Double threshold, Integer windowHours) {
        public Views {
            if (threshold == null || !(threshold > 0 && threshold <= 1)) {
                throw new IllegalArgumentException("sparta.video.views.threshold must be above 0 and at most 1");
            }
            if (windowHours == null || windowHours < 1) {
                throw new IllegalArgumentException("sparta.video.views.window-hours must be at least 1");
            }
        }
    }
}
