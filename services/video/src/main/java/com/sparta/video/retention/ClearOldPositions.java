package com.sparta.video.retention;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.sparta.platform.jobs.JobContext;
import com.sparta.platform.jobs.SpartaJob;
import com.sparta.video.history.HistorySettings;

/**
 * The job video.clear-old-positions (VID-24, FR-RS-04, CR-20): daily at shared.purge.daily-cron, on one pod (its
 * lease, PLT-07). A resume point not saved for video.watch.resume-retention-days (7) is cleared: position_s NULL,
 * played_s 0, version + 1; the History entry stays (it goes at 90 days, {@link VideoJobs}).
 *
 * <p>Batches of shared.purge.batch-size (1,000), the oldest first, through V10's partial index of the rows that still
 * have one (D196 a), one transaction each, until a short batch or the lease asks to stop. A save during a batch gives
 * its row a new ctid, so the batch passes it over; its last_watched_at is then now, so it is not old any more. Rows
 * cleared count in {@code job_rows_deleted_total{job=video.clear-old-positions}}.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class ClearOldPositions {

    static final String NAME = "video.clear-old-positions";

    /** The rows with a resume point older than the retention (parameter 1, seconds); V10's index. */
    private static final String OLD = "(position_s IS NOT NULL OR played_s > 0)"
            + " AND last_watched_at < now() - make_interval(secs => ?)";
    /** One batch: parameters 1 = retention in seconds, 2 = batch size, 3 = retention again. */
    private static final String CLEAR_BATCH = "UPDATE watch_history SET position_s = NULL, played_s = 0,"
            + " version = version + 1 WHERE ctid IN (SELECT ctid FROM watch_history WHERE " + OLD
            + " ORDER BY last_watched_at LIMIT ?) AND " + OLD;

    private final JdbcTemplate sql;
    private final Duration kept;
    private final int batch;

    public ClearOldPositions(JdbcTemplate sql, HistorySettings settings,
            @Value("${sparta.purge.batch-size}") int batch) {
        if (batch < 1) {
            throw new IllegalArgumentException("sparta.purge.batch-size must be at least 1");
        }
        this.sql = sql;
        this.kept = Duration.ofDays(settings.watch().resumeRetentionDays());
        this.batch = batch;
    }

    @SpartaJob(name = NAME, cron = "${sparta.purge.daily-cron}")
    public void run(JobContext context) {
        while (!context.shouldStop()) {
            int cleared = sql.update(CLEAR_BATCH, kept.toSeconds(), batch, kept.toSeconds());
            context.reportProgress(cleared);
            if (cleared < batch) {
                return;
            }
        }
    }
}
