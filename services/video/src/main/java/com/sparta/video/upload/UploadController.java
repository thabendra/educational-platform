package com.sparta.video.upload;

import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.sparta.platform.conventions.Idempotent;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.video.upload.CompleteService.CompleteUploadRequest;
import com.sparta.video.upload.CompleteService.VideoStatus;
import com.sparta.video.upload.PartUrlService.PartUrls;
import com.sparta.video.upload.PartUrlService.PartUrlsRequest;
import com.sparta.video.upload.PartUrlService.UploadState;
import com.sparta.video.upload.UploadService.UploadStarted;

/**
 * The upload's REST calls (contracts/openapi/video-api.yaml, tag uploads).
 *
 * <ul>
 *   <li>POST /v1/uploads (startUpload, VID-02): a bearer route, so the gateway checked the access token and sent
 *       X-User-Id and X-Role (GW-02), and it limits starts to 10 a minute per user (GW-03). Only a vendor may start
 *       (FR-UP-01); the channel is the caller (FR-UP-04). The Idempotency-Key is required, and the reply is stored in
 *       the database in the same transaction as the rows (CON-04, decision D127 a: the credential is in it, so a
 *       repeat gets the same one).</li>
 *   <li>POST /v1/uploads/{uploadId}/part-urls (getPartUrls) and GET /v1/uploads/{uploadId} (getUpload), VID-03: the
 *       upload credential in X-Upload-Token, which the gateway passes untouched (A-12); 60 part-URL requests a minute
 *       per upload (GW-03). Not idempotent: safe to repeat. An uploadId that is not a UUID is 404 UPLOAD_NOT_FOUND.</li>
 *   <li>POST /v1/uploads/{uploadId}/complete (completeUpload, VID-04): the upload credential too; no Idempotency-Key in
 *       the contract, since the ended credential repeats the same 202 for 10 minutes (CR-24).</li>
 *   <li>POST …/pause, POST …/resume (200 UploadState) and DELETE /v1/uploads/{uploadId} (cancelUpload, 202), VID-05:
 *       the upload credential too; all safe to repeat.</li>
 * </ul>
 */
@RestController
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class UploadController {

    static final String USER = "X-User-Id";
    static final String ROLE = "X-Role";
    static final String VENDOR_ROLE = "VENDOR";
    static final String TOKEN = "X-Upload-Token";

    private final UploadService uploads;
    private final PartUrlService parts;
    private final CompleteService completes;
    private final PauseCancelService pauses;

    public UploadController(UploadService uploads, PartUrlService parts, CompleteService completes,
            PauseCancelService pauses) {
        this.uploads = uploads;
        this.parts = parts;
        this.completes = completes;
        this.pauses = pauses;
    }

    @PostMapping("/v1/uploads")
    @ResponseStatus(HttpStatus.CREATED)
    @Idempotent(scope = "video.startUpload")
    public UploadStarted startUpload(@RequestHeader(name = USER, required = false) String userId,
            @RequestHeader(name = ROLE, required = false) String role,
            @RequestBody(required = false) StartUploadRequest body) {
        UUID vendorId = vendor(userId, role);   // who first: a call without the gateway is 401, never 400
        if (body == null) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "body");
        }
        return uploads.start(vendorId, body);
    }

    @PostMapping("/v1/uploads/{uploadId}/part-urls")
    public PartUrls getPartUrls(@RequestHeader(name = TOKEN, required = false) String credential,
            @PathVariable String uploadId, @RequestBody(required = false) PartUrlsRequest body) {
        return parts.partUrls(credential, upload(uploadId), body);
    }

    /** 202: processing starts later (the outbox sends process.video); a repeat within 10 minutes gets the same. */
    @PostMapping("/v1/uploads/{uploadId}/complete")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public VideoStatus completeUpload(@RequestHeader(name = TOKEN, required = false) String credential,
            @PathVariable String uploadId, @RequestBody(required = false) CompleteUploadRequest body) {
        return completes.complete(credential, upload(uploadId), body);
    }

    @PostMapping("/v1/uploads/{uploadId}/pause")
    public UploadState pauseUpload(@RequestHeader(name = TOKEN, required = false) String credential,
            @PathVariable String uploadId) {
        return pauses.pause(credential, upload(uploadId));
    }

    @PostMapping("/v1/uploads/{uploadId}/resume")
    public UploadState resumeUpload(@RequestHeader(name = TOKEN, required = false) String credential,
            @PathVariable String uploadId) {
        return pauses.resume(credential, upload(uploadId));
    }

    /** 202 when everything is deleted (the page waits for it); also sent with keepalive when the tab closes. */
    @DeleteMapping("/v1/uploads/{uploadId}")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public UploadState cancelUpload(@RequestHeader(name = TOKEN, required = false) String credential,
            @PathVariable String uploadId) {
        return pauses.cancel(credential, upload(uploadId));
    }

    @GetMapping("/v1/uploads/{uploadId}")
    public UploadState getUpload(@RequestHeader(name = TOKEN, required = false) String credential,
            @PathVariable String uploadId) {
        return parts.state(credential, upload(uploadId));
    }

    static UUID upload(String uploadId) {
        try {
            return UUID.fromString(uploadId);
        } catch (IllegalArgumentException e) {
            throw new SpartaException(ErrorCode.UPLOAD_NOT_FOUND);
        }
    }

    /** The caller's id when they are a vendor: no or a wrong user id, or no role, is 401; another role 403. */
    static UUID vendor(String userId, String role) {
        UUID id;
        try {
            id = UUID.fromString(userId.strip());
        } catch (RuntimeException e) {   // null or not a UUID
            throw new SpartaException(ErrorCode.UNAUTHENTICATED);
        }
        if (role == null || role.isBlank()) {
            throw new SpartaException(ErrorCode.UNAUTHENTICATED);
        }
        if (!VENDOR_ROLE.equals(role.strip())) {
            throw new SpartaException(ErrorCode.FORBIDDEN);
        }
        return id;
    }
}
