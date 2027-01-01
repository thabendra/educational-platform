package com.sparta.video.delete;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.sparta.contracts.events.EventTypes;
import com.sparta.contracts.events.VideoDeleted;
import com.sparta.platform.outbox.Outbox;
import com.sparta.video.delete.DeleteStore.Hidden;
import com.sparta.video.home.FeedCache;
import com.sparta.video.vendor.VendorSignals;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * A removed vendor's videos (VID-18, FR-VM-07, FR-VM-08, NFR-RE-09, §5.7): on {@link VendorSignals.Removed}, inside
 * the account.removed handler's transaction (BEFORE_COMMIT, VID-01 D118 a), so a failure rolls the copy back too and
 * the event comes again.
 *
 * <p>Every AVAILABLE, PREPARING, REJECTED or DELETE_FAILED video of the vendor becomes DELETING with the reason
 * "Channel removed", not reported; each gets a delete_jobs row and a video.deleted (D177 a: DELETE_FAILED ones too,
 * as the spec says). VID-16's job then deletes them, 10 rows a run, and a PREPARING video's raw file goes first, so
 * the Worker stops. VID-06 ends the vendor's uploads on the same signal. After the commit the cached Latest page is
 * dropped (D179 a). A repeated account.removed sends no signal, and would find nothing left to change.
 *
 * <p>Metric {@code video_vendor_removed_videos_total}; log {@code vendor.videos_removed} (vendorId, count).
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class RemovedVendorVideos {

    static final String REASON = "Channel removed";
    /** Prometheus shows it as video_vendor_removed_videos_total. */
    static final String METRIC = "video.vendor.removed.videos";

    private static final Logger log = LoggerFactory.getLogger(RemovedVendorVideos.class);

    private final DeleteStore store;
    private final Outbox outbox;
    private final FeedCache feed;
    private final MeterRegistry meters;

    public RemovedVendorVideos(DeleteStore store, Outbox outbox, FeedCache feed, MeterRegistry meters) {
        this.store = store;
        this.outbox = outbox;
        this.feed = feed;
        this.meters = meters;
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    void onRemoved(VendorSignals.Removed signal) {
        List<Hidden> hidden = store.hideAllOf(signal.vendorId(), REASON);
        store.addJobs(hidden.stream().map(Hidden::videoId).toList());
        for (Hidden video : hidden) {
            outbox.add(EventTypes.VIDEO_DELETED, video.videoId(), video.version(),
                    new VideoDeleted(video.videoId(), video.vendorId(), video.title(), REASON, false));
        }
        meters.counter(METRIC).increment(hidden.size());
        log.atInfo().addKeyValue("event", "vendor.videos_removed").addKeyValue("vendorId", signal.vendorId())
                .addKeyValue("count", hidden.size()).log("vendor.videos_removed");
    }

    /** The removed channel's videos leave the cached Latest page; a lost one only delays its refresh. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    void afterRemoved(VendorSignals.Removed signal) {
        feed.evict();
    }
}
