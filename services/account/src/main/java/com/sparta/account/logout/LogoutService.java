package com.sparta.account.logout;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.sparta.account.jwt.Role;
import com.sparta.account.session.RefreshTokens;
import com.sparta.account.session.SessionService;
import com.sparta.account.video.ActiveUploads;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Logout and logout-all (ACC-07, §5.5): end this device's session, or every session of the user.
 *
 * <ol>
 *   <li>The caller: X-User-Id and X-Role, which only the gateway sets from the checked access token (GW-02). Missing
 *       or not well formed is 401 UNAUTHENTICATED (decision D23 a).</li>
 *   <li>logout: the refresh token must be well formed (400 FIELD_INVALID, decision D20 a).</li>
 *   <li>A VENDOR with an upload in UPLOADING can't log out: 409 UPLOAD_IN_PROGRESS, the sessions stay (FR-UP-20).
 *       Only vendors are asked; Video failing counts as no upload ({@link ActiveUploads}).</li>
 *   <li>logout ends the token's session only when it is this user's; logout-all ends them all. Both are safe to
 *       repeat: an unknown, ended or other user's token is still a 204, so nothing is given away.</li>
 * </ol>
 *
 * <p>Account Redis down is 503. Never logged: the refresh token.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class LogoutService {

    static final String METRIC = "logout";

    private static final Logger log = LoggerFactory.getLogger(LogoutService.class);

    /** Who is logging out, as the gateway forwarded it. */
    public record Caller(UUID userId, Role role) {

        /** From the X-User-Id and X-Role headers; anything else than a user id and a known role is 401. */
        public static Caller of(String userId, String role) {
            try {
                return new Caller(UUID.fromString(userId.trim()), Role.valueOf(role.trim()));
            } catch (RuntimeException e) {   // null, not a UUID, not a role
                throw new SpartaException(ErrorCode.UNAUTHENTICATED);
            }
        }
    }

    private final SessionService sessions;
    private final ActiveUploads uploads;
    private final MeterRegistry meters;

    public LogoutService(SessionService sessions, ActiveUploads uploads, MeterRegistry meters) {
        this.sessions = sessions;
        this.uploads = uploads;
        this.meters = meters;
    }

    /** POST /v1/auth/logout: the session of this refresh token, when it is the caller's. */
    public void logout(Caller caller, String refreshToken) {
        if (!RefreshTokens.isWellFormed(refreshToken)) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "refreshToken");
        }
        noUploadRunning(caller, "one");
        boolean ended = sessions.endOne(refreshToken, caller.userId());
        done(caller, "one", ended);
    }

    /** POST /v1/auth/logout-all: every session of the caller, also when this device's has already ended. */
    public void logoutAll(Caller caller) {
        noUploadRunning(caller, "all");
        sessions.endAll(caller.userId());
        done(caller, "all", true);
    }

    private void noUploadRunning(Caller caller, String kind) {
        if (caller.role() == Role.VENDOR && uploads.uploading(caller.userId())) {
            count(kind, "upload_in_progress");
            throw new SpartaException(ErrorCode.UPLOAD_IN_PROGRESS);
        }
    }

    private void done(Caller caller, String kind, boolean ended) {
        count(kind, "ok");
        log.atInfo().addKeyValue("event", "logout").addKeyValue("userId", caller.userId()).addKeyValue("kind", kind)
                .addKeyValue("ended", ended).log("logout");
    }

    private void count(String kind, String result) {
        meters.counter(METRIC, "kind", kind, "result", result).increment();
    }
}
