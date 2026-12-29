package com.sparta.account.login;

import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.sparta.account.jwt.Role;
import com.sparta.account.password.PasswordHasher;
import com.sparta.account.session.AuthTokens;
import com.sparta.account.session.SessionService;
import com.sparta.account.session.Tokens;
import com.sparta.account.signup.AccountSignupProperties;
import com.sparta.account.signup.SignupRules;
import com.sparta.account.user.User;
import com.sparta.account.user.UserRepository;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Login (ACC-06, §5.5 flow 5): one login for every role, by email and password.
 *
 * <ol>
 *   <li>The fields; then the lock of the email, before any hashing (429 ACCOUNT_LOCKED).</li>
 *   <li>The password: Argon2id against the account's hash, or against a dummy hash when there is no account or no
 *       password, so every failure takes the same time (FR-LI-02).</li>
 *   <li>Only then the status: SUSPENDED is 403 and counts no failure (FR-LI-05); REMOVED and INVITED look like a
 *       wrong password.</li>
 *   <li>A failure goes through record_failure: 401 INVALID_CREDENTIALS, or 429 when it locked the email.</li>
 *   <li>Success: login_ok (the count and a pending reset), last_login_at (and a new hash when the Argon2 cost
 *       changed), a session (Remember me for customers only; a Super Admin's older session ends): 200 AuthTokens.</li>
 * </ol>
 *
 * <p>Redis or the database down is 503: nobody logs in without the lockout check. Never logged: the password and the
 * email (login.locked carries {@link LoginStore#emailHash}).
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class LoginService {

    static final String METRIC = "login";

    private static final Logger log = LoggerFactory.getLogger(LoginService.class);

    private final LoginStore store;
    private final UserRepository users;
    private final PasswordHasher passwords;
    private final SessionService sessions;
    private final MeterRegistry meters;
    private final int passwordMax;

    public LoginService(LoginStore store, UserRepository users, PasswordHasher passwords, SessionService sessions,
            AccountSignupProperties settings, MeterRegistry meters) {
        this.store = store;
        this.users = users;
        this.passwords = passwords;
        this.sessions = sessions;
        this.meters = meters;
        this.passwordMax = settings.password().maxLength();
    }

    public AuthTokens login(String email, String password, boolean rememberMe) {
        if (!SignupRules.validEmail(email)) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "email");
        }
        if (password == null || password.isEmpty() || password.length() > passwordMax) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "password");
        }
        String e = LoginStore.normal(email);
        OptionalLong locked = store.lockedFor(e);
        if (locked.isPresent()) {
            throw refused("locked", locked(locked.getAsLong()));
        }

        Optional<User> found = users.findByEmail(e);
        String hash = found.map(User::getPasswordHash).orElse(null);
        boolean right = hash == null ? passwords.dummyCheck(password) : passwords.matches(password, hash);
        if (!right) {
            throw failure(e);
        }
        User user = found.orElseThrow();   // a right password means there is an account
        switch (user.getStatus()) {
            case ACTIVE -> {
            }
            case SUSPENDED -> throw refused("suspended", new SpartaException(ErrorCode.ACCOUNT_SUSPENDED));
            case REMOVED, INVITED -> throw failure(e);
        }

        store.loginOk(e);
        users.recordLogin(user.getId(), passwords.needsRehash(hash) ? passwords.hash(password) : null);
        Tokens tokens = sessions.create(user.getId(), user.getRole(), rememberMe && user.getRole() == Role.CUSTOMER);
        log.atInfo().addKeyValue("event", "login.ok").addKeyValue("userId", user.getId())
                .addKeyValue("role", user.getRole()).log("login.ok");
        count("ok");
        return AuthTokens.of(tokens, user);
    }

    /** A wrong password, an unknown email, or a removed or invited account: all the same to the caller. */
    private SpartaException failure(String email) {
        return switch (store.recordFailure(email)) {
            case LoginStore.Failure.Counted counted -> refused("wrong",
                    new SpartaException(ErrorCode.INVALID_CREDENTIALS));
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

    private SpartaException refused(String result, SpartaException e) {
        count(result);
        return e;
    }

    private void count(String result) {
        meters.counter(METRIC, "result", result).increment();
    }
}
