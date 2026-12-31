package com.sparta.video.processing;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.sparta.contracts.events.Channels;
import com.sparta.contracts.events.EventTypes;
import com.sparta.contracts.events.ProcessingResult;
import com.sparta.contracts.events.ProcessingResult.Outcome;
import com.sparta.contracts.events.VideoPublished;
import com.sparta.contracts.events.VideoRejected;
import com.sparta.platform.listener.AfterCommit;
import com.sparta.platform.listener.SpartaListener;
import com.sparta.platform.outbox.Outbox;
import com.sparta.video.processing.ProcessingStore.Changed;
import com.sparta.video.processing.ProcessingStore.Channel;
import com.sparta.video.processing.ProcessingStore.Processed;
import com.sparta.video.upload.RawStorage;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * The Worker's answer on sparta-results (VID-07, §5.2, FR-PR-03 to FR-PR-08, CR-09): one processing.result per job, the
 * plain payload (a work queue: no envelope). The handler runs in the listener's transaction; every change is
 * conditional on PREPARING, so a repeated or late result changes nothing (no dedupe, PLT-05).
 *
 * <ul>
 *   <li>DONE → AVAILABLE with published_at, the ladder, size and card image; the job DONE; video.published with the
 *       channel's name and its version from vendor_copy. After the commit: the home feed's first page is dropped
 *       (feed:latest:p1, VID-13), so the video shows within seconds.</li>
 *   <li>REJECTED with a code the vendor can fix → REJECTED with its plain words; video.rejected; after the commit the
 *       half-made streams and card image go (the raw file stays until the vendor deletes the video, §8.11).</li>
 *   <li>FAILED (the Worker's tries all failed), or a code nobody knows → DELETING with FAILED's words; video.rejected;
 *       after the commit the raw files and the media go, then DELETED, or DELETE_FAILED when S3 kept failing (the vendor
 *       sees "Delete again", VID-17). A crash in between leaves DELETING, for VID-16's delete jobs (D147 a).</li>
 *   <li>A late DONE for a video being deleted (DELETING, DELETED): its streams are deleted again, no event.</li>
 * </ul>
 *
 * <p>Metric {@code video_processing_results_total{outcome}}; logs {@code video.published}, {@code video.rejected}.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
class ProcessingResultListener {

    /** VID-13's cached first page of home's Latest videos. */
    static final String FEED_LATEST = "feed:latest:p1";
    static final String METRIC = "video.processing.results";

    private static final Logger log = LoggerFactory.getLogger(ProcessingResultListener.class);
    private static final List<String> BEING_DELETED = List.of("DELETING", "DELETED");

    private final ProcessingStore store;
    private final MediaFiles media;
    private final RawStorage raw;
    private final Outbox outbox;
    private final StringRedisTemplate redis;
    private final MeterRegistry meters;

    ProcessingResultListener(ProcessingStore store, MediaFiles media, RawStorage raw, Outbox outbox,
            StringRedisTemplate redis, MeterRegistry meters) {
        this.store = store;
        this.media = media;
        this.raw = raw;
        this.outbox = outbox;
        this.redis = redis;
        this.meters = meters;
    }

    @SpartaListener(queue = Channels.RESULTS, type = EventTypes.Names.PROCESSING_RESULT, dedupe = false)
    void onResult(ProcessingResult result) {
        Outcome outcome = result.outcome() == null ? Outcome.UNKNOWN : result.outcome();
        meters.counter(METRIC, "outcome", outcome.name().toLowerCase(Locale.ROOT)).increment();
        if (outcome == Outcome.DONE) {
            done(result);
        } else if (outcome == Outcome.REJECTED && RejectReasons.known(result.reason())) {
            rejected(result);
        } else {
            failed(result);
        }
    }

    private void done(ProcessingResult result) {
        UUID videoId = result.videoId();
        Optional<Changed> published = store.publish(videoId, processed(result));
        if (published.isEmpty()) {
            late(videoId);
            return;
        }
        Changed video = published.get();
        Channel channel = store.channel(video.vendorId()).orElseThrow(() -> new IllegalStateException(
                "no vendor_copy row for vendor " + video.vendorId() + ": the copy comes first, try again"));
        store.finishJob(result.jobId(), true, null);
        outbox.add(EventTypes.VIDEO_PUBLISHED, videoId, video.version(), new VideoPublished(videoId, video.vendorId(),
                channel.name(), channel.nameVersion(), video.title(), video.description(), result.thumbnailKey(),
                result.durationSec(), video.publishedAt()));
        AfterCommit.run(this::dropLatestFeed);
        log.atInfo().addKeyValue("event", "video.published").addKeyValue("videoId", videoId)
                .addKeyValue("vendorId", video.vendorId()).log("video.published");
    }

    private void rejected(ProcessingResult result) {
        UUID videoId = result.videoId();
        String words = RejectReasons.text(result.reason());
        Optional<Changed> rejected = store.reject(videoId, words);
        if (rejected.isEmpty()) {
            ignored(videoId);
            return;
        }
        store.finishJob(result.jobId(), false, result.reason().name());
        rejectedEvent(videoId, rejected.get(), words, result.reason().name());
        AfterCommit.run(() -> media.deleteVideo(videoId));
    }

    private void failed(ProcessingResult result) {
        UUID videoId = result.videoId();
        Optional<Changed> deleting = store.startDeleting(videoId, RejectReasons.FAILED);
        if (deleting.isEmpty()) {
            ignored(videoId);
            return;
        }
        String code = result.reason() == null ? "FAILED" : result.reason().name();
        store.finishJob(result.jobId(), false, code);
        rejectedEvent(videoId, deleting.get(), RejectReasons.FAILED, code);
        AfterCommit.run(() -> {
            boolean rawGone = raw.deleteRaw(videoId);
            boolean mediaGone = media.deleteVideo(videoId);
            store.finishDeleting(videoId, rawGone && mediaGone);
        });
    }

    private void rejectedEvent(UUID videoId, Changed video, String words, String code) {
        outbox.add(EventTypes.VIDEO_REJECTED, videoId, video.version(),
                new VideoRejected(videoId, video.vendorId(), video.title(), words));
        AfterCommit.run(this::dropLatestFeed);
        log.atInfo().addKeyValue("event", "video.rejected").addKeyValue("videoId", videoId)
                .addKeyValue("reasonCode", code).log("video.rejected");
    }

    /** A DONE that came after the video left PREPARING: being deleted → its streams go again (FR-PR-03). */
    private void late(UUID videoId) {
        String status = store.status(videoId).orElse(null);
        if (BEING_DELETED.contains(status)) {
            AfterCommit.run(() -> media.deleteVideo(videoId));
            log.atInfo().addKeyValue("event", "processing.late_result").addKeyValue("videoId", videoId)
                    .addKeyValue("status", status).log("processing.late_result: its streams are deleted again");
        } else {
            ignored(videoId);
        }
    }

    private static void ignored(UUID videoId) {
        log.atInfo().addKeyValue("event", "processing.result_ignored").addKeyValue("videoId", videoId)
                .log("processing.result_ignored: the video is no longer PREPARING (a repeat or a late result)");
    }

    private void dropLatestFeed() {
        redis.delete(FEED_LATEST);   // a failure is logged by AfterCommit; the key also expires by itself (VID-13)
    }

    /** A DONE's fields; the ladder as labels (720 → 720p), highest first as the Worker sends them. */
    static Processed processed(ProcessingResult result) {
        if (result.durationSec() == null || result.width() == null || result.height() == null
                || result.qualities() == null || result.qualities().isEmpty() || result.thumbnailKey() == null) {
            throw new IllegalArgumentException("a DONE result needs durationSec, width, height, qualities and"
                    + " thumbnailKey");
        }
        List<String> ladder = result.qualities().stream().map(height -> height + "p").toList();
        return new Processed(ladder, Math.toIntExact(result.durationSec()), Math.toIntExact(result.width()),
                Math.toIntExact(result.height()), result.thumbnailKey());
    }
}
