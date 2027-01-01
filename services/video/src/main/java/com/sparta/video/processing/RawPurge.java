package com.sparta.video.processing;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import com.sparta.platform.jobs.JobContext;
import com.sparta.platform.jobs.SpartaJob;
import com.sparta.video.processing.ProcessingStore.RawDue;
import com.sparta.video.upload.RawStorage;

/**
 * The job video.purge-raw (VID-22, §8.11, §8.13): daily at shared.purge.daily-cron (02:00 UTC), on one pod (its lease,
 * PLT-07). The raw upload of an AVAILABLE video goes video.raw.retention-days-after-available (7) after it was
 * published: until then it can be processed again after a Worker bug. A REJECTED video keeps its raw file until the
 * vendor deletes it (CR-09); a deleted one loses it in VID-16's job.
 *
 * <p>Batches of {@value #BATCH}, oldest published first, each after the last one seen (D189 a): a video whose delete
 * fails is passed over and tried again the next day, so it neither blocks the others nor loops the run. The files go
 * by {@link RawStorage#deleteRaw} (source and both thumbnail keys, 3 attempts, a missing key counts as deleted, D190
 * a), then raw_deleted_at is set. Each video done counts in {@code job_rows_deleted_total{job=video.purge-raw}}.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class RawPurge {

    /** video.raw.retention-days-after-available of the catalogue (D191 a). */
    @ConfigurationProperties("sparta.video.raw")
    public record Retention(Integer retentionDaysAfterAvailable) {
        public Retention {
            if (retentionDaysAfterAvailable == null || retentionDaysAfterAvailable < 1) {
                throw new IllegalArgumentException(
                        "sparta.video.raw.retention-days-after-available must be at least 1");
            }
        }

        public Duration kept() {
            return Duration.ofDays(retentionDaysAfterAvailable);
        }
    }

    static final String NAME = "video.purge-raw";
    static final int BATCH = 100;

    private final ProcessingStore store;
    private final Predicate<UUID> deleteRaw;
    private final Duration kept;

    @Autowired
    public RawPurge(ProcessingStore store, RawStorage raw, Retention retention) {
        this(store, raw::deleteRaw, retention);
    }

    /** With another way to delete the raw files (the tests: one that fails). */
    public RawPurge(ProcessingStore store, Predicate<UUID> deleteRaw, Retention retention) {
        this.store = store;
        this.deleteRaw = deleteRaw;
        this.kept = retention.kept();
    }

    @SpartaJob(name = NAME, cron = "${sparta.purge.daily-cron}")
    public void run(JobContext context) {
        RawDue after = null;
        while (!context.shouldStop()) {
            List<RawDue> batch = store.rawPurgeBatch(kept, after, BATCH);
            for (RawDue video : batch) {
                if (context.shouldStop()) {
                    return;
                }
                if (deleteRaw.test(video.id()) && store.rawDeleted(video.id())) {
                    context.reportProgress(1);
                }
            }
            if (batch.size() < BATCH) {
                return;
            }
            after = batch.getLast();
        }
    }
}
