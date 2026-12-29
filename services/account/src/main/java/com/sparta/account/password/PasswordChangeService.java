package com.sparta.account.password;

import java.time.Instant;
import java.util.Map;
import java.util.OptionalLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.sparta.account.grpc.Callers.Caller;
import com.sparta.account.jwt.Role;
import com.sparta.account.login.LoginStore;
import com.sparta.account.session.RefreshTokens;
import com.sparta.account.session.SessionService;
import com.sparta.account.session.Tokens;
import com.sparta.account.signup.AccountSignupProperties;
import com.sparta.account.signup.SignupRules;
import com.sparta.account.user.User;
import com.sparta.account.user.UserRepository;
import com.sparta.account.user.UserStatus;
import com.sparta.account.video.ActiveUploads;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Change the password from the profile (ACC-12, FR-PF-04 to FR-PF-06, FR-UP-20, FR-FP-13), for every role.
 *
 * <ol>
 *   <li>The fields: currentPassword present, the new password by the sign-up's rule and its confirmation, this
 *       device's refresh token of the right form (FIELD_INVALID, PASSWORD_MISMATCH). No failure is counted.</li>
 *   <li>The caller's account must be ACTIVE (UNAUTHENTICATED, as the profile, decision D27 a); a locked email →
 *       ACCOUNT_LOCKED with retryAfterSec.</li>
 *   <li>A VENDOR with an upload running → UPLOAD_IN_PROGRESS (Video, fail open, as logout).</li>
 *   <li>A wrong currentPassword counts towards the login's lockout (record_failure): INVALID_CURRENT_PASSWORD, or
 *       ACCOUNT_LOCKED when it locked the email.</li>
 *   <li>The new password equal to the current one → PASSWORD_SAME_AS_CURRENT: the current one was just proved, so a
 *       plain comparison says it (decision D50 a).</li>
 *   <li>{@link PasswordChanger#save}: the hash, password_changed_at and the email row in one transaction.</li>
 *   <li>After commit: login_ok (the failures and the pending reset, FR-FP-13, decision D48 a), every session ends,
 *       one new session for this device, a Remember me one when its old session was (decision D49 a). Account Redis
 *       down here: UNAVAILABLE and an ERROR log; refresh refuses the older sessions anyway (password_changed_at).</li>
 * </ol>
 * Never logged: a password, the refresh token or the email.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class PasswordChangeService {

    /** account_password_changed_total{result=ok|invalid_current|locked|upload_in_progress|same_password|unavailable}. */
    static final String METRIC = "account.password.changed";

    private static final Logger log = LoggerFactory.getLogger(PasswordChangeService.class);

    /** When the password changed, and this device's new tokens. */
    public record PasswordChanged(Instant changedAt, Tokens tokens) {
    }

    private final UserRepository users;
    private final PasswordHasher passwords;
    private final SignupRules rules;
    private final LoginStore logins;
    private final ActiveUploads uploads;
    private final SessionService sessions;
    private final PasswordChanger changer;
    private final MeterRegistry meters;
    private final int passwordMax;

    public PasswordChangeService(UserRepository users, PasswordHasher passwords, SignupRules rules, LoginStore logins,
            ActiveUploads uploads, SessionService sessions, PasswordChanger changer, AccountSignupProperties settings,
            MeterRegistry meters) {
        this.users = users;
        this.passwords = passwords;
        this.rules = rules;
        this.logins = logins;
        this.uploads = uploads;
        this.sessions = sessions;
        this.changer = changer;
        this.meters = meters;
        this.passwordMax = settings.password().maxLength();
    }

    /** The texts as gRPC gives them: an empty one is a missing one. */
    public PasswordChanged change(Caller caller, String currentPassword, String newPassword, String newPasswordConfirm,
            String refreshToken) {
        if (empty(currentPassword) || currentPassword.length() > passwordMax) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "currentPassword");
        }
        rules.checkNewPassword(orNull(newPassword), orNull(newPasswordConfirm));
        if (empty(refreshToken) || !RefreshTokens.isWellFormed(refreshToken)) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "refreshToken");
        }

        User user = users.findById(caller.userId()).filter(u -> u.getStatus() == UserStatus.ACTIVE)
                .orElseThrow(() -> new SpartaException(ErrorCode.UNAUTHENTICATED));
        String email = user.getEmail();
        OptionalLong locked = logins.lockedFor(email);
        if (locked.isPresent()) {
            throw refused("locked", locked(locked.getAsLong()));
        }
        if (user.getRole() == Role.VENDOR && uploads.uploading(user.getId())) {
            throw refused("upload_in_progress", new SpartaException(ErrorCode.UPLOAD_IN_PROGRESS));
        }
        if (!passwords.matches(currentPassword, user.getPasswordHash())) {
            throw wrongCurrent(email);
        }
        if (newPassword.equals(currentPassword)) {
            throw refused("same_password", new SpartaException(ErrorCode.PASSWORD_SAME_AS_CURRENT, "newPassword"));
        }

        boolean rememberMe = user.getRole() == Role.CUSTOMER && sessions.rememberMeOf(refreshToken, user.getId());
        Instant changedAt = changer.save(user, newPassword)
                .orElseThrow(() -> new SpartaException(ErrorCode.UNAUTHENTICATED));   // suspended or removed meanwhile
        try {
            logins.loginOk(email);
            Tokens tokens = changer.newSession(user, rememberMe);
            log.atInfo().addKeyValue("event", "password.changed").addKeyValue("userId", user.getId())
                    .log("password.changed");
            count("ok");
            return new PasswordChanged(changedAt, tokens);
        } catch (RuntimeException e) {
            // The password is changed; old sessions still end at their next refresh (password_changed_at).
            log.atError().addKeyValue("event", "password.change_incomplete").addKeyValue("userId", user.getId())
                    .addKeyValue("error", e.getClass().getSimpleName()).log("password.change_incomplete");
            count("unavailable");
            throw e;
        }
    }

    /** A wrong current password is a failed login of the email (FR-PF-04): counted, and the 5th locks it. */
    private SpartaException wrongCurrent(String email) {
        return switch (logins.recordFailure(email)) {
            case LoginStore.Failure.Counted counted -> refused("invalid_current",
                    new SpartaException(ErrorCode.INVALID_CURRENT_PASSWORD, "currentPassword"));
            case LoginStore.Failure.Locked lock -> {
                log.atWarn().addKeyValue("event", "login.locked").addKeyValue("emailHash", LoginStore.emailHash(email))
                        .addKeyValue("retryAfterSec", lock.retryAfterSec()).log("login.locked");
                yield refused("locked", locked(lock.retryAfterSec()));
            }
        };
    }

    private static SpartaException locked(long retryAfterSec) {
        return new SpartaException(ErrorCode.ACCOUNT_LOCKED, null, Map.of("retryAfterSec", retryAfterSec));
    }

    private static boolean empty(String text) {
        return text == null || text.isEmpty();
    }

    private static String orNull(String text) {
        return empty(text) ? null : text;
    }

    private SpartaException refused(String result, SpartaException e) {
        count(result);
        return e;
    }

    private void count(String result) {
        meters.counter(METRIC, "result", result).increment();
    }
}
