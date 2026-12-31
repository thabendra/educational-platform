package com.sparta.video.upload;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.sparta.contracts.events.EventTypes;
import com.sparta.contracts.events.VideoUploadAutoDeleted;
import com.sparta.platform.jobs.JobContext;
import com.sparta.platform.jobs.ScheduledJob;
import com.sparta.platform.outbox.Outbox;
import com.sparta.video.upload.UploadCredentials.EndState;
import com.sparta.video.upload.UploadStore.EndedVideo;
import com.sparta.video.upload.UploadStore.SweepRule;
import com.sparta.video.upload.UploadStore.Sweepable;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * The job video.upload-sweeper (VID-06, FR-UP-11, FR-UP-12, FR-VM-08, §5.1): every sweeper-interval-sec (60 s, fixed,
 * no start delay: the jobs library adds none to jobs of a minute or less), on one pod (its lock, PLT-07).
 *
 * <p>It ends, oldest activity first, in batches of {@value #BATCH}: a manual pause older than 20 minutes
 * (MANUAL_PAUSE_20_MIN), 10 minutes without a heartbeat and not paused by hand (NETWORK_10_MIN), and the uploads of a
 * suspended or removed vendor (end_reason). Each upload in its own transaction (decision D142 a, as cancel):
 *
 * <ol>
 *   <li>the row deleted only while its rule still holds, so a resume, heartbeat, complete or cancel that came first
 *       wins; the video UPLOADING → UPLOAD_ENDED; for the two time rules, video.upload_auto_deleted in the outbox
 *       (Notification: a list-only notice). A vendor suspended or removed gets none: they can't log in anyway.</li>
 *   <li>after the commit ({@link UploadEnding}): S3 abort and the raw thumbnail; the credential ended ENDED (a browser
 *       that comes back hears 410), or deleted for a suspended or removed vendor.</li>
 * </ol>
 *
 * <p>Safe late or twice: it works from the rows. An upload that fails is logged and left to the next run. Metric
 * {@code video_upload_ended_total{reason}}; log {@code upload.swept}.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class UploadSweeper implements ScheduledJob {

    static final String NAME = "video.upload-sweeper";
    static final int BATCH = 100;

    private static final Logger log = LoggerFactory.getLogger(UploadSweeper.class);

    private final UploadStore store;
    private final UploadEnding ending;
    private final Outbox outbox;
    private final TransactionTemplate transaction;
    private final UploadProperties settings;
    private final MeterRegistry meters;

    public UploadSweeper(UploadStore store, UploadEnding ending, Outbox outbox, PlatformTransactionManager transactions,
            UploadProperties settings, MeterRegistry meters) {
        this.store = store;
        this.ending = ending;
        this.outbox = outbox;
        this.transaction = new TransactionTemplate(transactions);
        this.settings = settings;
        this.meters = meters;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String cron() {
        return settings.sweeperCron();
    }

    /** Batches until none is left, nothing in a batch could be ended, or the scheduler asks to stop. */
    @Override
    public void run(JobContext context) {
        while (!context.shouldStop()) {
            List<Sweepable> batch = store.sweepable(settings.manualPauseLife(), settings.networkSilence(), BATCH);
            int ended = 0;
            for (Sweepable sweepable : batch) {
                if (context.shouldStop()) {
                    return;
                }
                if (sweep(sweepable)) {
                    ended++;
                    context.reportProgress(1);   // shown in job.finished
                }
            }
            if (batch.size() < BATCH || ended == 0) {
                return;
            }
        }
    }

    /** Ends one upload; false when another call came first or it failed (the next run tries again). */
    boolean sweep(Sweepable sweepable) {
        UploadStore.UploadRow upload = sweepable.upload();
        try {
            Optional<EndedVideo> ended = transaction.execute(status -> {
                if (!store.deleteIfSweepable(upload.uploadId(), settings.manualPauseLife(),
                        settings.networkSilence())) {
                    return Optional.<EndedVideo>empty();
                }
                Optional<EndedVideo> video = store.endUpload(upload.videoId());
                if (video.isEmpty()) {
                    status.setRollbackOnly();   // not UPLOADING with its row there: leave it as it is
                    return video;
                }
                VideoUploadAutoDeleted.Rule rule = eventRule(sweepable.rule());
                if (rule != null) {
                    outbox.add(EventTypes.VIDEO_UPLOAD_AUTO_DELETED, upload.videoId(), video.get().version(),
                            new VideoUploadAutoDeleted(upload.uploadId(), upload.vendorId(), video.get().title(), rule));
                }
                return video;
            });
            if (ended == null || ended.isEmpty()) {
                return false;
            }
        } catch (RuntimeException e) {
            log.atWarn().addKeyValue("event", "upload.sweep_failed").addKeyValue("videoId", upload.videoId())
                    .addKeyValue("error", e.getClass().getSimpleName())
                    .log("upload.sweep_failed: the next run tries again");
            return false;
        }
        boolean vendorGone = eventRule(sweepable.rule()) == null;
        ending.cleanUp(upload, vendorGone ? null : EndState.ENDED);
        meters.counter(PauseCancelService.METRIC, "reason", sweepable.rule().name().toLowerCase(Locale.ROOT))
                .increment();
        log.atInfo().addKeyValue("event", "upload.swept").addKeyValue("videoId", upload.videoId())
                .addKeyValue("uploadId", upload.uploadId()).addKeyValue("rule", sweepable.rule().name())
                .log("upload.swept");
        return true;
    }

    /** The event's rule for the two time rules; none for a suspended or removed vendor. */
    static VideoUploadAutoDeleted.Rule eventRule(SweepRule rule) {
        return switch (rule) {
            case MANUAL_PAUSE -> VideoUploadAutoDeleted.Rule.MANUAL_PAUSE_20_MIN;
            case NETWORK -> VideoUploadAutoDeleted.Rule.NETWORK_10_MIN;
            case VENDOR_SUSPENDED, VENDOR_REMOVED -> null;
        };
    }
}
