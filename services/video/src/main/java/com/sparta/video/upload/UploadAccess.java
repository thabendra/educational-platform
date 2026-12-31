package com.sparta.video.upload;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.video.upload.UploadCredentials.EndState;
import com.sparta.video.upload.UploadCredentials.Touched;
import com.sparta.video.upload.UploadStore.UploadRow;

/**
 * Who may act on an upload (VID-03, A-12, CR-24; decision D132 a): the calls after the start (part URLs, state,
 * complete, pause, resume, cancel) bring the upload credential in X-Upload-Token, never the JWT. One check for all:
 *
 * <pre>
 *   credential (Redis, one call)   missing, another upload's, 24 h old  → 401 UPLOAD_CREDENTIAL_INVALID
 *                                  ended                                 → Ended(state)    (only the result again)
 *   uploads row (PostgreSQL)       there                                 → Live(row)
 *                                  gone, the video UPLOAD_ENDED          → Ended(ENDED)    (swept, not marked yet)
 *                                  gone, another status                  → Gone(status)    (completed, not marked yet)
 * </pre>
 *
 * Each call decides what Ended and Gone mean for it; {@link #active} is the part-URL rule. A credential is bound to its
 * upload by the uploadId it was issued for, so upload A's credential never opens upload B (NFR-SE-04).
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class UploadAccess {

    static final String UPLOAD_ENDED = "UPLOAD_ENDED";

    /** What the credential and the database say about the upload. */
    public sealed interface Access {
    }

    /** A running upload. */
    public record Live(UploadRow row) implements Access {
    }

    /** It ended (completed, cancelled, swept); the credential can only hear this again. */
    public record Ended(UUID videoId, UUID vendorId, EndState state) implements Access {
    }

    /** The row is gone but the credential is not marked ended: a crash between the two (VID-04). */
    public record Gone(UUID videoId, UUID vendorId, String videoStatus) implements Access {
    }

    private final UploadCredentials credentials;
    private final UploadStore store;
    private final UploadProperties settings;
    private final Clock clock;

    @Autowired
    public UploadAccess(UploadCredentials credentials, UploadStore store, UploadProperties settings) {
        this(credentials, store, settings, Clock.systemUTC());
    }

    UploadAccess(UploadCredentials credentials, UploadStore store, UploadProperties settings, Clock clock) {
        this.credentials = credentials;
        this.store = store;
        this.settings = settings;
        this.clock = clock;
    }

    /** The upload behind this credential; extend: a part-URL request or a resume (the heartbeat). */
    public Access open(String credential, UUID uploadId, boolean extend) {
        return open(credential, uploadId, extend ? settings.credentialIdle() : null);
    }

    /**
     * The same, setting the credential's life to {@code life} (null: unchanged); a manual pause gives 20 minutes. A row
     * whose vendor was suspended or removed (end_reason, VID-06) is already Ended ENDED: the sweeper removes it within
     * 60 s, and nothing may go on meanwhile (decision D143 a).
     */
    public Access open(String credential, UUID uploadId, Duration life) {
        Touched touched = credentials.touch(credential, uploadId, life, clock.instant());
        return switch (touched) {
            case UploadCredentials.Ended ended -> new Ended(ended.videoId(), ended.vendorId(), ended.state());
            case UploadCredentials.Valid valid -> store.upload(uploadId).<Access>map(row -> row.endReason() == null
                    ? new Live(row) : new Ended(row.videoId(), row.vendorId(), EndState.ENDED)).orElseGet(() -> {
                String status = store.videoStatus(valid.videoId()).orElse(null);
                return UPLOAD_ENDED.equals(status) ? new Ended(valid.videoId(), valid.vendorId(), EndState.ENDED)
                        : new Gone(valid.videoId(), valid.vendorId(), status);
            });
        };
    }

    /**
     * A running upload that may get part URLs: ended → 410 UPLOAD_ENDED; gone → 404 UPLOAD_NOT_FOUND; paused by hand →
     * 409 UPLOAD_NOT_ACTIVE (resume first, VID-05).
     */
    public UploadRow active(String credential, UUID uploadId) {
        return switch (open(credential, uploadId, true)) {
            case Ended ended -> throw new SpartaException(ErrorCode.UPLOAD_ENDED);
            case Gone gone -> throw new SpartaException(ErrorCode.UPLOAD_NOT_FOUND);
            case Live live when live.row().pausedManually() -> throw new SpartaException(ErrorCode.UPLOAD_NOT_ACTIVE);
            case Live live -> live.row();
        };
    }
}
