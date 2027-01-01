package com.sparta.video.retention;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.sparta.platform.jobs.PurgeJob;
import com.sparta.platform.jobs.PurgeRegistration;
import com.sparta.video.views.ViewSettings;

/**
 * Video's plain retention purges (VID-24, NFR-PR-02, §8.12). The platform (PLT-07) runs each one daily at
 * shared.purge.daily-cron, on one pod, in batches of shared.purge.batch-size (the oldest rows first, through the time
 * column's index); safe to run late or twice. Rows deleted: job_rows_deleted_total{job}. A retention of 0 or less
 * stops start-up (PurgeRegistration, D197 a).
 *
 * <p>Kept: videos rows (tombstones, FR-DL-14) and vendor_copy rows. The outbox and processed events are purged by
 * their libraries (PLT-04, PLT-05); resume points are cleared by {@link ClearOldPositions}; raw files by VID-22.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
class VideoJobs {

    static final String HISTORY = "video.purge-history";
    static final String VIEWS = "video.purge-views";
    static final String PROCESSING_JOBS = "video.purge-processing-jobs";

    /** History entries not watched for video.history.retention-days (90, FR-HI-06; index watch_history_last_idx). */
    @Bean
    PurgeRegistration videoPurgeHistory(@Value("${sparta.video.history.retention-days}") int days) {
        return PurgeJob.register(HISTORY, "watch_history", "last_watched_at", Duration.ofDays(days), "");
    }

    /**
     * View records outside the "once per window" of video.views.window-hours (24, §8.12; index views_last_idx): the
     * same setting the counter uses, so a row still inside its window is never deleted.
     */
    @Bean
    PurgeRegistration videoPurgeViews(ViewSettings settings) {
        return PurgeJob.register(VIEWS, "views", "last_counted_at",
                Duration.ofHours(settings.views().windowHours()), "");
    }

    /**
     * Processing attempts older than video.retention.processing-jobs-days (30, §8.12; index
     * processing_jobs_created_idx), whatever their status: SQS keeps a message at most 14 days, so no result can
     * still come for them (D197 a).
     */
    @Bean
    PurgeRegistration videoPurgeProcessingJobs(
            @Value("${sparta.video.retention.processing-jobs-days}") int days) {
        return PurgeJob.register(PROCESSING_JOBS, "processing_jobs", "created_at", Duration.ofDays(days), "");
    }
}
