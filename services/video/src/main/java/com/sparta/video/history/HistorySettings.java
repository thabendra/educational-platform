package com.sparta.video.history;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The resume and History settings (VID-11), defaults in contracts/config/config-catalogue.yaml.
 *
 * @param watch   how long a resume point and the played time count (video.watch.resume-retention-days, 7)
 * @param history rows per History page, also its most (video.history.page-size, 15, FR-HI-08)
 */
@ConfigurationProperties("sparta.video")
public record HistorySettings(Watch watch, History history) {

    /** PageArgs' largest page (CON-04). */
    static final int MAX_PAGE = 50;

    public HistorySettings {
        if (watch == null || history == null) {
            throw new IllegalArgumentException("sparta.video.watch and sparta.video.history must be set");
        }
    }

    public record Watch(Integer resumeRetentionDays) {
        public Watch {
            if (resumeRetentionDays == null || resumeRetentionDays < 1) {
                throw new IllegalArgumentException("sparta.video.watch.resume-retention-days must be at least 1");
            }
        }
    }

    public record History(Integer pageSize) {
        public History {
            if (pageSize == null || pageSize < 1 || pageSize > MAX_PAGE) {
                throw new IllegalArgumentException("sparta.video.history.page-size must be 1 to " + MAX_PAGE);
            }
        }
    }
}
