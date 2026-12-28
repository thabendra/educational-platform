package com.sparta.account.session;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * What rotate_refresh found for a refresh token (ACC-02): the session went on with a new token, the session is
 * gone, or the token was used before (theft, NFR-SE-17).
 */
public sealed interface Rotation {

    /**
     * Rotated: the new refresh token is the session's one working token.
     *
     * @param sid        the session
     * @param userId     its user, whose status and role the service reads next
     * @param rememberMe whether it is a Remember me session
     * @param createdAt  when it was created (ACC-10 compares it with users.password_changed_at)
     * @param ttlSec     the session's life from now
     * @param repeated   true when this was the one allowed repeat of a lost answer (CR-17)
     */
    record Rotated(UUID sid, UUID userId, boolean rememberMe, Instant createdAt, long ttlSec, boolean repeated)
            implements Rotation {

        public Rotated {
            Objects.requireNonNull(sid, "sid");
            Objects.requireNonNull(userId, "userId");
            Objects.requireNonNull(createdAt, "createdAt");
        }
    }

    /** No session has this token: idle timeout, logout, or ended (401 SESSION_EXPIRED). */
    record Expired() implements Rotation {
    }

    /** The token was used before, outside the one allowed repeat: every session of the user must end. */
    record Reused(UUID userId) implements Rotation {

        public Reused {
            Objects.requireNonNull(userId, "userId");
        }
    }
}
