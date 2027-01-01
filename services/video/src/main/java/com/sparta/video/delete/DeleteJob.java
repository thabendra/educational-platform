package com.sparta.video.delete;

import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.sparta.platform.jobs.JobContext;
import com.sparta.platform.jobs.ScheduledJob;
import com.sparta.video.delete.DeleteStore.Job;
import com.sparta.video.processing.MediaFiles;
import com.sparta.video.upload.RawStorage;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * The job video.delete-jobs (VID-16, §5.7 Flow 7, FR-UP-15, FR-HI-07, FR-DL-14, NFR-RE-07): every
 * video.delete.job-interval-sec (10 s, fixed), on one pod (its lease, PLT-07), up to {@value #BATCH} due rows a run.
 *
 * <p>Each row in its own transaction, claimed FOR UPDATE SKIP LOCKED (D173 a): first the files, the raw ones
 * (source and thumbnail, so a Worker still preparing it stops, WRK-02), then streams/{id}/ and thumbnails/{id}/ in
 * sparta-media, then the CloudFront invalidation; a missing file counts as deleted. All done: the history and view
 * rows deleted, the video DELETED, the row removed. A step failed: attempts + 1 and the next try after
 * video.delete.retry-backoff-sec (60 s, then 300 s); the last of video.delete.max-attempts (3): DELETE_FAILED, still
 * hidden. A pod that dies mid-row leaves the row as it was: its lock ends with the connection, and the next run takes
 * it again. Metric {@code video_delete_total{result=done|retry|failed}}; log {@code video.delete_failed} (WARN,
 * videoId, attempts, error); the reason is never read here.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class DeleteJob implements ScheduledJob {

    static final String NAME = "video.delete-jobs";
    static final int BATCH = 10;
    /** Prometheus shows it as video_delete_total. */
    static final String METRIC = "video.delete";

    private static final Logger log = LoggerFactory.getLogger(DeleteJob.class);

    private final DeleteStore store;
    private final RawStorage raw;
    private final MediaFiles media;
    private final CdnInvalidation cdn;
    private final TransactionTemplate transaction;
    private final DeleteSettings.Delete settings;
    private final MeterRegistry meters;

    public DeleteJob(DeleteStore store, RawStorage raw, MediaFiles media, CdnInvalidation cdn,
            PlatformTransactionManager transactions, DeleteSettings settings, MeterRegistry meters) {
        this.store = store;
        this.raw = raw;
        this.media = media;
        this.cdn = cdn;
        this.transaction = new TransactionTemplate(transactions);
        this.settings = settings.delete();
        this.meters = meters;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String cron() {
        return settings.jobCron();
    }

    /** Up to {@value #BATCH} rows, until none is due or the scheduler asks to stop. */
    @Override
    public void run(JobContext context) {
        for (int i = 0; i < BATCH && !context.shouldStop(); i++) {
            Optional<Job> done;
            try {
                done = transaction.execute(status -> store.claimDue().map(this::process));
            } catch (RuntimeException e) {   // the database: the row stays as it was, the next run tries again
                log.atWarn().addKeyValue("event", "video.delete_failed").addKeyValue("error",
                        e.getClass().getSimpleName()).log("video.delete_failed: the next run tries again");
                return;
            }
            if (done == null || done.isEmpty()) {
                return;
            }
            context.reportProgress(1);
        }
    }

    /** One claimed row, inside its transaction. */
    Job process(Job job) {
        UUID videoId = job.videoId();
        String error = cleanUp(videoId);
        if (error == null) {
            store.finish(videoId);
            meters.counter(METRIC, "result", "done").increment();
            log.atInfo().addKeyValue("event", "video.files_deleted").addKeyValue("videoId", videoId)
                    .addKeyValue("attempts", job.attempts() + 1).log("video.files_deleted");
            return job;
        }
        int attempts = job.attempts() + 1;
        boolean last = attempts >= settings.maxAttempts();
        if (last) {
            store.fail(videoId);
        } else {
            store.retry(videoId, attempts, settings.backoffAfter(attempts), error);
        }
        meters.counter(METRIC, "result", last ? "failed" : "retry").increment();
        log.atWarn().addKeyValue("event", "video.delete_failed").addKeyValue("videoId", videoId)
                .addKeyValue("attempts", attempts).addKeyValue("error", error)
                .log(last ? "video.delete_failed: DELETE_FAILED" : "video.delete_failed: tried again later");
        return job;
    }

    /** Null when every file is gone; else which step failed. */
    private String cleanUp(UUID videoId) {
        try {
            if (!raw.deleteRaw(videoId)) {
                return "RAW_NOT_DELETED";
            }
            if (!media.deleteVideo(videoId)) {
                return "MEDIA_NOT_DELETED";
            }
            if (!cdn.invalidate(videoId)) {
                return "CDN_NOT_INVALIDATED";
            }
            return null;
        } catch (RuntimeException e) {   // anything the steps didn't expect counts as a failed try
            return e.getClass().getSimpleName();
        }
    }
}
