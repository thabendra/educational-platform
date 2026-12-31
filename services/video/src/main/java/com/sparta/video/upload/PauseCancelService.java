package com.sparta.video.upload;

import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.web.RequestIds;
import com.sparta.video.upload.PartUrlService.UploadState;
import com.sparta.video.upload.UploadAccess.Access;
import com.sparta.video.upload.UploadAccess.Ended;
import com.sparta.video.upload.UploadAccess.Gone;
import com.sparta.video.upload.UploadAccess.Live;
import com.sparta.video.upload.UploadCredentials.EndState;
import com.sparta.video.upload.UploadStore.UploadRow;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Pause, resume and cancel of an upload (VID-05, §5.1, FR-UP-09 to FR-UP-14, FR-UP-19, CR-24), with the upload
 * credential.
 *
 * <ul>
 *   <li>Pause (manual): pause_kind MANUAL and paused_at, once (a repeat keeps the first time and gets the same state);
 *       the credential lives 20 minutes, as long as the pause may (decision D138 a). The 20-minute rule is VID-06's.</li>
 *   <li>Resume (a manual pause, or after a network loss with no call): no pause, activity now, the credential back to
 *       900 s; the state from S3 ListParts, so the browser sends only the missing parts.</li>
 *   <li>Cancel: synchronous. One transaction first (decision D137 a): the video UPLOADING → UPLOAD_ENDED, only from
 *       UPLOADING, and the row deleted, so only the winner of a race with complete or the sweeper cleans S3. Then
 *       AbortMultipartUpload (3 attempts) and the raw thumbnail, both only logged when they fail (the lifecycle rule
 *       and VID-22 are the safety nets), then the credential ended CANCELLED. 202 CANCELLED; no notification.</li>
 *   <li>After the end: pause and resume 410 UPLOAD_ENDED; cancel 202 again with CANCELLED or ENDED, or 409
 *       INVALID_STATE when the upload completed.</li>
 * </ul>
 *
 * <p>Metric {@code video_upload_ended_total{reason=cancel}} (VID-06 adds its reasons).
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class PauseCancelService {

    /** Prometheus shows it as video_upload_ended_total. */
    static final String METRIC = "video.upload.ended";
    static final String UPLOAD_ENDED = "UPLOAD_ENDED";

    private static final Logger log = LoggerFactory.getLogger(PauseCancelService.class);

    private final UploadAccess access;
    private final UploadStore store;
    private final RawStorage storage;
    private final UploadCredentials credentials;
    private final PartUrlService states;
    private final TransactionTemplate transaction;
    private final UploadProperties settings;
    private final MeterRegistry meters;

    public PauseCancelService(UploadAccess access, UploadStore store, RawStorage storage,
            UploadCredentials credentials, PartUrlService states, PlatformTransactionManager transactions,
            UploadProperties settings, MeterRegistry meters) {
        this.access = access;
        this.store = store;
        this.storage = storage;
        this.credentials = credentials;
        this.states = states;
        this.transaction = new TransactionTemplate(transactions);
        this.settings = settings;
        this.meters = meters;
    }

    /** POST /v1/uploads/{uploadId}/pause. */
    public UploadState pause(String credential, UUID uploadId) {
        running(access.open(credential, uploadId, settings.manualPauseLife()));
        store.pause(uploadId);   // false: already paused, the first paused_at stays
        return states.running(again(uploadId));
    }

    /** POST /v1/uploads/{uploadId}/resume. */
    public UploadState resume(String credential, UUID uploadId) {
        running(access.open(credential, uploadId, true));
        if (!store.resume(uploadId)) {
            throw new SpartaException(ErrorCode.UPLOAD_ENDED);   // ended meanwhile
        }
        return states.running(again(uploadId));
    }

    /** DELETE /v1/uploads/{uploadId}. */
    public UploadState cancel(String credential, UUID uploadId) {
        return switch (access.open(credential, uploadId, false)) {
            case Ended ended when ended.state() == EndState.COMPLETED ->
                throw new SpartaException(ErrorCode.INVALID_STATE);
            case Ended ended -> ended(uploadId, ended.state());   // a repeat, or the sweeper was first
            case Gone gone when gone.videoStatus() == null -> throw new SpartaException(ErrorCode.UPLOAD_NOT_FOUND);
            case Gone gone -> throw new SpartaException(ErrorCode.INVALID_STATE);   // completed, not marked yet
            case Live live -> cancelled(live.row());
        };
    }

    private UploadState cancelled(UploadRow upload) {
        Boolean won = transaction.execute(status -> {
            if (store.endUpload(upload.videoId()).isEmpty()) {
                return false;
            }
            store.deleteUpload(upload.uploadId());
            return true;
        });
        if (!Boolean.TRUE.equals(won)) {
            if (UPLOAD_ENDED.equals(store.videoStatus(upload.videoId()).orElse(null))) {
                return ended(upload.uploadId(), EndState.ENDED);   // the sweeper won; it cleans S3 itself
            }
            throw new SpartaException(ErrorCode.INVALID_STATE);   // complete won
        }
        storage.abort(upload.videoId(), upload.s3UploadId());
        storage.deleteThumbnail(upload.videoId(), upload.thumbnailExt());
        try {
            credentials.end(upload.credentialHash(), EndState.CANCELLED);
        } catch (RuntimeException e) {   // Redis down: the row is gone, so a repeat finds the video UPLOAD_ENDED
            log.atWarn().addKeyValue("event", "upload.credential_not_ended").addKeyValue("videoId", upload.videoId())
                    .log("upload.credential_not_ended: a repeat answers ENDED");
        }
        meters.counter(METRIC, "reason", "cancel").increment();
        log.atInfo().addKeyValue("event", "upload.cancelled").addKeyValue("videoId", upload.videoId())
                .addKeyValue("uploadId", upload.uploadId()).addKeyValue("requestId", MDC.get(RequestIds.MDC_KEY))
                .log("upload.cancelled");
        return ended(upload.uploadId(), EndState.CANCELLED);
    }

    /** A running upload, or why pause and resume can't go on: ended or completed → 410, never was → 404. */
    private static UploadRow running(Access access) {
        return switch (access) {
            case Live live -> live.row();
            case Gone gone when gone.videoStatus() == null -> throw new SpartaException(ErrorCode.UPLOAD_NOT_FOUND);
            case Gone gone -> throw new SpartaException(ErrorCode.UPLOAD_ENDED);
            case Ended ended -> throw new SpartaException(ErrorCode.UPLOAD_ENDED);
        };
    }

    private UploadRow again(UUID uploadId) {
        return store.upload(uploadId).orElseThrow(() -> new SpartaException(ErrorCode.UPLOAD_ENDED));
    }

    private static UploadState ended(UUID uploadId, EndState state) {
        return new UploadState(uploadId, state.name(), 0, List.of(), null, null);
    }
}
