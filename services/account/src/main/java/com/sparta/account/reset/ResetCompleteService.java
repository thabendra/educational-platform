package com.sparta.account.reset;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.sparta.account.password.PasswordHasher;
import com.sparta.account.reset.ResetStore.Taken;
import com.sparta.account.session.AuthTokens;
import com.sparta.account.session.RefreshTokens;
import com.sparta.account.session.SessionService;
import com.sparta.account.session.Tokens;
import com.sparta.account.signup.SignupRules;
import com.sparta.account.user.User;
import com.sparta.account.user.UserRepository;
import com.sparta.account.user.UserStatus;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.outbox.Outbox;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Password reset, set the new password (ACC-10, §5.16 flow 16, FR-FP-05 to FR-FP-09, FR-FP-12 to FR-FP-15).
 *
 * <ol>
 *   <li>The fields: resetToken present (FIELD_INVALID), the new password by the sign-up's rule and its confirmation
 *       (FIELD_INVALID, PASSWORD_MISMATCH). A resetId that is not a UUID names no reset: 404.</li>
 *   <li>take_reset_token takes the token once (decision D43 a): none, malformed, or for another reset → 401
 *       RESET_TOKEN_INVALID (decision D46 a).</li>
 *   <li>The account as the database has it now: REMOVED (or no row) → 404 RESET_NOT_FOUND, SUSPENDED → 403
 *       (FR-FP-14).</li>
 *   <li>The current password again → 400 PASSWORD_SAME_AS_CURRENT, and the token is put back for its time left.</li>
 *   <li>One transaction: the new Argon2id hash, password_changed_at, version + 1, and the outbox row
 *       email:password_changed (FR-FP-08). The database down: 503, and the token is put back.</li>
 *   <li>After commit: end_reset (the lockout and the reset, FR-FP-07, FR-FP-13), every session ends (FR-FP-06), one
 *       new session for this device (no Remember me) → 200 AuthTokens. Account Redis down here: 503 and an ERROR
 *       log; refresh refuses the older sessions anyway (password_changed_at, decision D44 a).</li>
 * </ol>
 * An upload keeps its own credential (FR-FP-15, A-12): nothing here touches it. Never logged: a password, the token
 * or the email.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class ResetCompleteService {

    /** account_reset_completed_total{result=ok|invalid_token|not_found|suspended|same_password|unavailable}. */
    static final String METRIC = "account.reset.completed";

    /** The SES template of the email (PLT-04's email:&lt;template&gt; rows); it is made outside this service. */
    static final String EMAIL = "email:password_changed";
    static final String EMAIL_TYPE = "account.password_changed";

    private static final Logger log = LoggerFactory.getLogger(ResetCompleteService.class);

    /** The email row's payload: {"to": ..., "templateData": {"name": ...}}. The address is private. */
    record PasswordChangedEmail(String to, TemplateData templateData) {

        @Override
        public String toString() {
            return "PasswordChangedEmail[to=<hidden>]";
        }
    }

    /** The name the email greets: a customer's first name, a vendor's channel name, or empty. */
    record TemplateData(String name) {
    }

    private final ResetStore store;
    private final UserRepository users;
    private final PasswordHasher passwords;
    private final SignupRules rules;
    private final SessionService sessions;
    private final Outbox outbox;
    private final TransactionTemplate transaction;
    private final MeterRegistry meters;
    private final Clock clock;

    public ResetCompleteService(ResetStore store, UserRepository users, PasswordHasher passwords, SignupRules rules,
            SessionService sessions, Outbox outbox, TransactionTemplate transaction, MeterRegistry meters,
            ObjectProvider<Clock> clock) {
        this.store = store;
        this.users = users;
        this.passwords = passwords;
        this.rules = rules;
        this.sessions = sessions;
        this.outbox = outbox;
        this.transaction = transaction;
        this.meters = meters;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    public AuthTokens complete(String resetId, String resetToken, String newPassword, String newPasswordConfirm) {
        if (resetToken == null) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "resetToken");
        }
        rules.checkNewPassword(newPassword, newPasswordConfirm);
        UUID id;
        try {
            id = UUID.fromString(resetId);
        } catch (IllegalArgumentException e) {
            throw refused("not_found", new SpartaException(ErrorCode.RESET_NOT_FOUND));
        }
        if (!RefreshTokens.isWellFormed(resetToken)) {
            throw refused("invalid_token", new SpartaException(ErrorCode.RESET_TOKEN_INVALID));
        }
        String tokenHash = RefreshTokens.hash(resetToken);
        Taken taken = store.take(tokenHash).filter(t -> t.resetId().equals(id))
                .orElseThrow(() -> refused("invalid_token", new SpartaException(ErrorCode.RESET_TOKEN_INVALID)));

        User user = changePassword(taken, tokenHash, newPassword);

        try {
            store.end(user.getEmail(), id);
            sessions.endAll(user.getId());
            Tokens tokens = sessions.create(user.getId(), user.getRole(), false);
            log.atInfo().addKeyValue("event", "password.reset").addKeyValue("userId", user.getId())
                    .log("password.reset");
            count("ok");
            return AuthTokens.of(tokens, user);
        } catch (RuntimeException e) {
            // The password is changed; old sessions still end at their next refresh (password_changed_at).
            log.atError().addKeyValue("event", "password.reset_incomplete").addKeyValue("userId", user.getId())
                    .addKeyValue("error", e.getClass().getSimpleName()).log("password.reset_incomplete");
            count("unavailable");
            throw e;
        }
    }

    /** Steps 3 to 5; the token is put back when the password is refused as the same, or the database fails. */
    private User changePassword(Taken taken, String tokenHash, String newPassword) {
        try {
            User user = active(users.findById(taken.userId()));
            if (passwords.matches(newPassword, user.getPasswordHash())) {
                store.restore(tokenHash, taken);
                throw refused("same_password", new SpartaException(ErrorCode.PASSWORD_SAME_AS_CURRENT,
                        "newPassword"));
            }
            String hash = passwords.hash(newPassword);
            Instant changedAt = clock.instant().truncatedTo(ChronoUnit.MILLIS);   // a session's createdAt unit
            transaction.executeWithoutResult(tx -> {
                long version = users.changePassword(user.getId(), hash, changedAt)
                        .orElseThrow(() -> refusalFor(users.findById(user.getId())));   // changed meanwhile
                outbox.add(EMAIL, EMAIL_TYPE, 1, user.getId(), version,
                        new PasswordChangedEmail(user.getEmail(), new TemplateData(nameOf(user))));
            });
            return user;
        } catch (SpartaException e) {
            throw e;
        } catch (RuntimeException e) {   // the database failed: the person may try again with the same token
            try {
                store.restore(tokenHash, taken);
            } catch (RuntimeException restoreFailed) {
                e.addSuppressed(restoreFailed);
            }
            throw e;
        }
    }

    private User active(Optional<User> found) {
        if (found.isPresent() && found.get().getStatus() == UserStatus.ACTIVE) {
            return found.get();
        }
        throw refusalFor(found);
    }

    /** SUSPENDED is 403 (FR-FP-14); REMOVED, INVITED or no row is a reset that no longer exists. */
    private SpartaException refusalFor(Optional<User> found) {
        if (found.isPresent() && found.get().getStatus() == UserStatus.SUSPENDED) {
            return refused("suspended", new SpartaException(ErrorCode.ACCOUNT_SUSPENDED));
        }
        return refused("not_found", new SpartaException(ErrorCode.RESET_NOT_FOUND));
    }

    static String nameOf(User user) {
        if (user.getFirstName() != null) {
            return user.getFirstName();
        }
        return user.getVendorName() == null ? "" : user.getVendorName();
    }

    private SpartaException refused(String result, SpartaException e) {
        count(result);
        return e;
    }

    private void count(String result) {
        meters.counter(METRIC, "result", result).increment();
    }
}
