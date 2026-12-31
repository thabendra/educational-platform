package com.sparta.video.delete;

import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.sparta.platform.conventions.Idempotent;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.video.upload.CompleteService.VideoStatus;

/**
 * POST /v1/videos/{videoId}/delete (deleteVideo of contracts/openapi/video-api.yaml, VID-16) and …/delete-again
 * (deleteVideoAgain, VID-17), as the gateway calls them:
 * X-User-Id and X-Role from the access token. VENDOR only (others FORBIDDEN, no user UNAUTHENTICATED); 202 DELETING.
 * The Idempotency-Key is required (the contract): a repeat with the same key gets the same reply.
 */
@RestController
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class DeleteController {

    static final String USER = "X-User-Id";
    static final String ROLE = "X-Role";
    static final String VENDOR_ROLE = "VENDOR";

    private final DeleteService deletes;

    public DeleteController(DeleteService deletes) {
        this.deletes = deletes;
    }

    @PostMapping("/v1/videos/{videoId}/delete")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Idempotent(scope = "video.deleteVideo")
    public VideoStatus deleteVideo(@RequestHeader(name = USER, required = false) String userId,
            @RequestHeader(name = ROLE, required = false) String role, @PathVariable String videoId,
            @RequestBody(required = false) DeleteVideoRequest body) {
        UUID vendor = vendor(userId, role);   // who first: a call without the gateway is 401, never 400
        return deletes.delete(vendor, video(videoId), body);
    }

    /** Delete again (deleteVideoAgain, VID-17): no body and no Idempotency-Key, as the contract says (D175 a). */
    @PostMapping("/v1/videos/{videoId}/delete-again")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public VideoStatus deleteVideoAgain(@RequestHeader(name = USER, required = false) String userId,
            @RequestHeader(name = ROLE, required = false) String role, @PathVariable String videoId) {
        UUID vendor = vendor(userId, role);
        return deletes.deleteAgain(vendor, video(videoId));
    }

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

    private static UUID video(String id) {
        try {
            return UUID.fromString(id.strip());
        } catch (IllegalArgumentException e) {
            throw new SpartaException(ErrorCode.NOT_FOUND);   // no id is no video of theirs
        }
    }
}
