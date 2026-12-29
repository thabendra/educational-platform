package com.sparta.account.session;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import com.sparta.account.jwt.Role;
import com.sparta.account.jwt.TokenIssuer;
import com.sparta.account.session.Rotation.Expired;
import com.sparta.account.session.Rotation.Reused;
import com.sparta.account.session.Rotation.Rotated;
import com.sparta.account.user.UserStatusReader;
import com.sparta.account.user.UserStatusReader.StatusAndRole;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.id.Ids;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * Sessions (ACC-02): create one, refresh it with rotation and reuse detection, end one or all. Used by sign-up's
 * first session (ACC-04), login (ACC-06), logout (ACC-07), password reset and change (ACC-10, ACC-12) and the
 * suspensions and removals (ACC-14 to ACC-17).
 *
 * <p>Every refresh reads the user again: a suspended user gets 403 ACCOUNT_SUSPENDED, a removed one looks like an
 * ended session, and a changed role goes into the new access token (NFR-SE-20). Reuse of a refresh token ends every
 * session of the user (NFR-SE-17). Counts account_refresh_total{result}; never logs a token or its hash.
 *
 * <p>Redis or the database down: the error handler answers 503. When that happens after the rotation, the caller
 * never saw the new token and may send the old one again within 30 s (CR-17).
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class SessionService {

    static final String METRIC = "account.refresh";

    /** The waits before the second and third try of endAllOrLog. */
    static final long[] END_ALL_BACKOFF_MS = {100, 200};

    private static final Logger log = LoggerFactory.getLogger(SessionService.class);

    private final SessionStore store;
    private final RefreshTokens tokens;
    private final TokenIssuer issuer;
    private final UserStatusReader users;
    private final AccountSessionProperties settings;
    private final MeterRegistry meters;
    private final Clock clock;

    public SessionService(SessionStore store, RefreshTokens tokens, TokenIssuer issuer, UserStatusReader users,
            AccountSessionProperties settings, MeterRegistry meters, ObjectProvider<Clock> clock) {
        this.store = store;
        this.tokens = tokens;
        this.issuer = issuer;
        this.users = users;
        this.settings = settings;
        this.meters = meters;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /**
     * A new session and its first tokens. A Super Admin has one session at a time: their older ones end first
     * (FR-LI-07). rememberMe: customers only; the caller decides (ACC-06).
     */
    public Tokens create(UUID userId, Role role, boolean rememberMe) {
        if (role == Role.SUPER_ADMIN) {
            store.endAll(userId);
        }
        String refreshToken = tokens.newToken();
        store.create(Ids.newId(), userId, role, RefreshTokens.hash(refreshToken), rememberMe, clock.instant());
        log.atInfo().addKeyValue("event", "session.created").addKeyValue("userId", userId)
                .addKeyValue("role", role).addKeyValue("rememberMe", rememberMe).log("session.created");
        return new Tokens(issuer.issue(userId, role), refreshToken, settings.ttlSec(rememberMe));
    }

    /**
     * POST /v1/auth/refresh: new tokens for a working (or once repeated) refresh token. Throws SESSION_EXPIRED,
     * REFRESH_TOKEN_REUSED or ACCOUNT_SUSPENDED.
     */
    public Tokens refresh(String refreshToken, boolean active) {
        String next = tokens.newToken();
        String nextHash = RefreshTokens.hash(next);
        Rotation rotation = store.rotate(RefreshTokens.hash(refreshToken), nextHash, clock.instant(), active);
        return switch (rotation) {
            case Expired expired -> throw refused("expired", ErrorCode.SESSION_EXPIRED);
            case Reused reused -> {
                store.endAll(reused.userId());
                log.atWarn().addKeyValue("event", "session.reuse").addKeyValue("userId", reused.userId())
                        .log("session.reuse");
                throw refused("reused", ErrorCode.REFRESH_TOKEN_REUSED);
            }
            case Rotated rotated -> forUser(rotated, next, nextHash);
        };
    }

    /**
     * The user as the database has them now decides whether the rotated session goes on. A session made before the
     * last password change ends (ACC-10's backstop, FR-FP-06): the change ends every session, also when its Redis
     * clean-up was missed. Both times are in whole milliseconds; a session of the same millisecond goes on.
     */
    private Tokens forUser(Rotated rotated, String next, String nextHash) {
        Optional<StatusAndRole> user = users.read(rotated.userId());
        switch (user.map(StatusAndRole::status).orElse(null)) {
            case ACTIVE -> {
                Instant changed = user.get().passwordChangedAt();
                if (changed != null && rotated.createdAt().isBefore(changed)) {
                    store.endOne(nextHash);
                    throw refused("password_changed", ErrorCode.SESSION_EXPIRED);
                }
                count(rotated.repeated() ? "repeated" : "ok");
                return new Tokens(issuer.issue(rotated.userId(), user.get().role()), next, rotated.ttlSec());
            }
            case SUSPENDED -> {
                store.endOne(nextHash);
                throw refused("suspended", ErrorCode.ACCOUNT_SUSPENDED);
            }
            case null, default -> {   // REMOVED looks like an ended session; INVITED or no row never had one
                store.endOne(nextHash);
                throw refused("expired", ErrorCode.SESSION_EXPIRED);
            }
        }
    }

    /**
     * Logout (ACC-07): the session of this refresh token ends, only when it is this user's. An unknown, ended or
     * other user's token changes nothing, and the caller can't tell which (the reply is the same).
     *
     * @return whether a session ended
     */
    public boolean endOne(String refreshToken, UUID userId) {
        return store.endOneOf(RefreshTokens.hash(refreshToken), userId) > 0;
    }

    /** Whether this refresh token's session is a Remember me session of this user (ACC-12, decision D49 a). */
    public boolean rememberMeOf(String refreshToken, UUID userId) {
        return store.rememberMe(RefreshTokens.hash(refreshToken), userId);
    }

    /** Every session of the user ends (logout everywhere, suspension, removal); access tokens die within 60 s. */
    public void endAll(UUID userId) {
        store.endAll(userId);
    }

    /**
     * Every session of the user ends, after a change that is already committed (a suspension, ACC-14; a removal,
     * ACC-17): tried 3 times (100 ms, 200 ms, decision D54 a). If Redis still fails, an ERROR log and no exception:
     * refresh refuses a user who is not ACTIVE anyway, so access still ends within 60 s (FR-LI-11).
     */
    public void endAllOrLog(UUID userId) {
        for (int attempt = 0; ; attempt++) {
            try {
                store.endAll(userId);
                return;
            } catch (RuntimeException e) {
                if (attempt == END_ALL_BACKOFF_MS.length) {
                    log.atError().addKeyValue("event", "account.sessions_not_ended").addKeyValue("userId", userId)
                            .addKeyValue("error", e.getClass().getSimpleName()).log("account.sessions_not_ended");
                    return;
                }
                pause(END_ALL_BACKOFF_MS[attempt]);
            }
        }
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Every session of the user but the one of this refresh token (a password change keeps the current one). */
    public void endAllExcept(UUID userId, String keepRefreshToken) {
        store.endAllExcept(userId, RefreshTokens.hash(keepRefreshToken));
    }

    private SpartaException refused(String result, ErrorCode code) {
        count(result);
        return new SpartaException(code);
    }

    private void count(String result) {
        Counter.builder(METRIC).description("Refreshes by result").tag("result", result).register(meters).increment();
    }
}
