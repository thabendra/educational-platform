package com.sparta.video.views;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.video.history.AvailableVideos;
import com.sparta.video.history.HistorySettings;
import com.sparta.video.views.ViewStore.Locked;
import com.sparta.video.watch.StreamViewers;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * RecordView (VID-12, FR-RS-07, CR-20, NFR-DI-03): the player reports when its real playback, added up over visits,
 * reaches video.views.threshold (0.75) of the duration. The server checks, then counts once per customer per video
 * per video.views.window-hours (24):
 *
 * <ol>
 *   <li>The video is AVAILABLE (VID-11's 5 s cache, else VIDEO_UNAVAILABLE) and the stream was accessed
 *       (stream_start, VID-10; none or Redis down → not counted).</li>
 *   <li>In one transaction, on the locked watch_history row (D160 a): playedSec ≥ 0.75 × duration, and playedSec ≤ the
 *       row's played time (0 after 7 days or without a row) + the seconds since the later of stream_start and the last
 *       save + 5 s. A failed check changes nothing.</li>
 *   <li>Accepted: played_s = 0, then the conditional upsert of views; the window's first view adds 1 to view_count,
 *       which only an AVAILABLE video takes (D161 a: a video deleted in the cache's 5 s rolls it all back).</li>
 * </ol>
 *
 * A report that doesn't count is no error: {@code counted: false}, with the reason in a DEBUG log line (D162 a).
 * Metric {@code video_views_total{counted}}.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class ViewService {

    static final String METRIC = "video.views";
    static final Duration SLACK = Duration.ofSeconds(5);

    private static final Logger log = LoggerFactory.getLogger(ViewService.class);

    private final ViewStore store;
    private final AvailableVideos available;
    private final StreamViewers viewers;
    private final TransactionTemplate transactions;
    private final ViewSettings.Views settings;
    private final int retentionDays;
    private final MeterRegistry meters;

    public ViewService(ViewStore store, AvailableVideos available, StreamViewers viewers,
            TransactionTemplate transactions, ViewSettings settings, HistorySettings history, MeterRegistry meters) {
        this.store = store;
        this.available = available;
        this.viewers = viewers;
        this.transactions = transactions;
        this.settings = settings.views();
        this.retentionDays = history.watch().resumeRetentionDays();
        this.meters = meters;
    }

    /** Whether this report counted as a view. */
    public boolean record(UUID customer, String videoId, int playedSec) {
        UUID video = id(videoId);
        if (playedSec < 0) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "played_sec");
        }
        int duration = available.duration(video).orElseThrow(() -> new SpartaException(ErrorCode.VIDEO_UNAVAILABLE));
        Instant start = viewers.startOf(customer, video);
        String refused;
        if (start == null) {
            refused = "no_stream_start";
        } else if (!enough(playedSec, duration, settings.threshold())) {
            refused = "under_threshold";
        } else {
            refused = transactions.execute(status -> {
                Locked row = store.lock(customer, video, retentionDays);
                if (!inTime(playedSec, row, start)) {
                    return "more_than_time_passed";
                }
                store.resetPlayed(customer, video);
                if (!store.markCounted(customer, video, settings.windowHours())) {
                    return "within_window";
                }
                if (store.addView(video) == 0) {
                    status.setRollbackOnly();
                    return "unavailable";
                }
                return null;
            });
        }
        boolean counted = refused == null;
        meters.counter(METRIC, "counted", Boolean.toString(counted)).increment();
        if (!counted) {
            log.atDebug().addKeyValue("event", "view.not_counted").addKeyValue("videoId", video)
                    .addKeyValue("reason", refused).log("view.not_counted");
        }
        return counted;
    }

    /** Three quarters (the threshold) of the duration, really played. */
    static boolean enough(int playedSec, int durationSec, double threshold) {
        return playedSec >= threshold * durationSec;
    }

    /** No more playback than time has passed since the later of the stream's start and the last save, + 5 s. */
    static boolean inTime(int playedSec, Locked row, Instant streamStart) {
        Instant from = row.lastWatchedAt() != null && row.lastWatchedAt().isAfter(streamStart)
                ? row.lastWatchedAt() : streamStart;
        long allowed = Math.max(0, Duration.between(from, row.now()).plus(SLACK).toSeconds());
        return playedSec <= row.base() + allowed;
    }

    private static UUID id(String value) {
        try {
            return UUID.fromString(value == null ? "" : value.strip());
        } catch (IllegalArgumentException e) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "video_id");
        }
    }
}
