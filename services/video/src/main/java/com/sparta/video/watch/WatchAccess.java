package com.sparta.video.watch;

import java.util.Set;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.video.watch.WatchStore.Video;

/**
 * Who may watch what (VID-10, D155 a), the same for the watch data (gRPC) and the stream access (REST), checked live
 * on every renewal (FR-DL-07):
 *
 * <pre>
 *                       AVAILABLE   PREPARING, REJECTED, DELETING,      UPLOADING, UPLOAD_ENDED,
 *                                   DELETE_FAILED, DELETED              an unknown id
 *  CUSTOMER             yes         VIDEO_UNAVAILABLE (410)             NOT_FOUND
 *  VENDOR, own video    yes         VIDEO_UNAVAILABLE                   NOT_FOUND
 *  VENDOR, another's    NOT_FOUND   NOT_FOUND                           NOT_FOUND
 *  SUPER_ADMIN          FORBIDDEN   FORBIDDEN                           FORBIDDEN
 * </pre>
 *
 * No user, or a role of no contract, is UNAUTHENTICATED; a video id that is not a UUID is NOT_FOUND.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class WatchAccess {

    static final String CUSTOMER = "CUSTOMER";
    static final String VENDOR = "VENDOR";
    static final String SUPER_ADMIN = "SUPER_ADMIN";
    /** Never sent for processing: as if it didn't exist. */
    private static final Set<String> NOT_A_VIDEO_YET = Set.of("UPLOADING", "UPLOAD_ENDED");

    /** The caller and the video they may watch; {@code own} is true for the video's vendor (uploadedAt, CR-24). */
    public record Allowed(UUID userId, String role, Video video, boolean own) {
    }

    private final WatchStore store;

    public WatchAccess(WatchStore store) {
        this.store = store;
    }

    public Allowed check(String userId, String role, String videoId) {
        UUID user = user(userId);
        String caller = role == null ? "" : role.strip();
        if (caller.equals(SUPER_ADMIN)) {
            throw new SpartaException(ErrorCode.FORBIDDEN);
        }
        if (!caller.equals(CUSTOMER) && !caller.equals(VENDOR)) {
            throw new SpartaException(ErrorCode.UNAUTHENTICATED);
        }
        Video video = store.find(id(videoId)).filter(found -> !NOT_A_VIDEO_YET.contains(found.status()))
                .orElseThrow(() -> new SpartaException(ErrorCode.NOT_FOUND));
        boolean own = video.vendorId().equals(user);
        if (caller.equals(VENDOR) && !own) {
            throw new SpartaException(ErrorCode.NOT_FOUND);   // another vendor learns nothing of it (FR-VL-10)
        }
        if (!"AVAILABLE".equals(video.status())) {
            throw new SpartaException(ErrorCode.VIDEO_UNAVAILABLE);
        }
        return new Allowed(user, caller, video, own);
    }

    private static UUID user(String userId) {
        try {
            return UUID.fromString(userId.strip());
        } catch (RuntimeException e) {   // null or not a UUID
            throw new SpartaException(ErrorCode.UNAUTHENTICATED);
        }
    }

    private static UUID id(String videoId) {
        try {
            return UUID.fromString(videoId == null ? "" : videoId.strip());
        } catch (IllegalArgumentException e) {
            throw new SpartaException(ErrorCode.NOT_FOUND);
        }
    }
}
