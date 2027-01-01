package com.sparta.video.delete;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.sparta.contracts.events.EventTypes;
import com.sparta.contracts.events.VideoDeleted;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.listener.AfterCommit;
import com.sparta.platform.outbox.Outbox;
import com.sparta.video.delete.DeleteStore.Hidden;
import com.sparta.video.home.FeedCache;
import com.sparta.video.upload.CompleteService.VideoStatus;

/**
 * Deleting one of the vendor's videos (VID-16, FR-DL-01 to FR-DL-06, FR-PR-03, FR-UP-15, BR-UP-05, BR-DL-02, CR-24):
 * hidden first, the files later; and deleting a failed one again (VID-17).
 *
 * <p>Rules (D174 a): the reason is trimmed, at most 500 characters, and required when reportToSuperAdmin is true
 * (FIELD_INVALID reason); reportToSuperAdmin must be there (FIELD_INVALID reportToSuperAdmin). Another vendor's or an
 * unknown video is NOT_FOUND; the vendor's own one in a state other than AVAILABLE, PREPARING or REJECTED is
 * INVALID_STATE (already deleting or deleted, DELETE_FAILED uses delete-again, an upload is cancelled instead).
 *
 * <p>In one transaction (the request's idempotency transaction): the video DELETING with its reason, a delete_jobs row
 * due now, and video.deleted in the outbox. After the commit the cached Latest page is dropped. The reason is never
 * logged.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class DeleteService {

    static final int REASON_MAX = 500;
    static final String DELETING = "DELETING";
    private static final Logger log = LoggerFactory.getLogger(DeleteService.class);

    private final DeleteStore store;
    private final Outbox outbox;
    private final FeedCache feed;

    public DeleteService(DeleteStore store, Outbox outbox, FeedCache feed) {
        this.store = store;
        this.outbox = outbox;
        this.feed = feed;
    }

    @Transactional
    public VideoStatus delete(UUID vendorId, UUID videoId, DeleteVideoRequest request) {
        if (request == null || request.reportToSuperAdmin() == null) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "reportToSuperAdmin");
        }
        String reason = request.reason() == null ? "" : request.reason().strip();
        boolean reported = request.reportToSuperAdmin();
        if (reason.length() > REASON_MAX || (reported && reason.isEmpty())) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "reason");
        }
        Hidden hidden = store.hide(videoId, vendorId, reason.isEmpty() ? null : reason, reported)
                .orElseThrow(() -> store.ownStatus(videoId, vendorId).isPresent()
                        ? new SpartaException(ErrorCode.INVALID_STATE) : new SpartaException(ErrorCode.NOT_FOUND));
        store.addJob(videoId);
        outbox.add(EventTypes.VIDEO_DELETED, videoId, hidden.version(),
                new VideoDeleted(videoId, vendorId, hidden.title(), reason, reported));
        AfterCommit.run(feed::evict);
        log.atInfo().addKeyValue("event", "video.deleting").addKeyValue("videoId", videoId)
                .addKeyValue("vendorId", vendorId).addKeyValue("reported", reported).log("video.deleting");
        return new VideoStatus(videoId, DELETING);
    }

    /**
     * Delete again (VID-17, FR-UP-15, §5.7): only a DELETE_FAILED video of the vendor's own (another's or an unknown
     * one NOT_FOUND, any other state INVALID_STATE, so a second press too). DELETING and a fresh job row in one
     * transaction; no second video.deleted, as the listeners ran when it was first hidden, and no cache to drop: it was
     * hidden all along.
     */
    @Transactional
    public VideoStatus deleteAgain(UUID vendorId, UUID videoId) {
        if (!store.hideAgain(videoId, vendorId)) {
            throw store.ownStatus(videoId, vendorId).isPresent() ? new SpartaException(ErrorCode.INVALID_STATE)
                    : new SpartaException(ErrorCode.NOT_FOUND);
        }
        store.addJobAgain(videoId);
        log.atInfo().addKeyValue("event", "video.delete_again").addKeyValue("videoId", videoId)
                .addKeyValue("vendorId", vendorId).log("video.delete_again");
        return new VideoStatus(videoId, DELETING);
    }
}
