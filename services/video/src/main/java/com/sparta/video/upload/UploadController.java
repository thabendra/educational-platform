package com.sparta.video.upload;

import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.sparta.platform.conventions.Idempotent;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.video.upload.UploadService.UploadStarted;

/**
 * POST /v1/uploads (contracts/openapi/video-api.yaml#startUpload): a bearer route, so the gateway checked the access
 * token and sent X-User-Id and X-Role (GW-02), and it limits starts to 10 a minute per user (GW-03). Only a vendor
 * may start (FR-UP-01); the channel is the caller (FR-UP-04). The Idempotency-Key is required, and the reply is stored
 * in the database in the same transaction as the rows (CON-04, decision D127 a: the credential is in it, so a repeat
 * gets the same one).
 */
@RestController
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class UploadController {

    static final String USER = "X-User-Id";
    static final String ROLE = "X-Role";
    static final String VENDOR = "VENDOR";

    private final UploadService uploads;

    public UploadController(UploadService uploads) {
        this.uploads = uploads;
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
        if (!VENDOR.equals(role.strip())) {
            throw new SpartaException(ErrorCode.FORBIDDEN);
        }
        return id;
    }
}
