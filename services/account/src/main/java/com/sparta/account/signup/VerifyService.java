package com.sparta.account.signup;

import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import com.sparta.account.jwt.Role;
import com.sparta.account.session.AuthTokens;
import com.sparta.account.session.SessionService;
import com.sparta.account.session.Tokens;
import com.sparta.account.user.User;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Verify sign-up code (ACC-04, §5.8 flow 9): the code's form, verify_otp (the sign-up, the code, its tries), then the
 * customer and account.created in one transaction, the end of the sign-up, and a session: 201 AuthTokens.
 *
 * <ul>
 *   <li>A code that isn't code.length digits is FIELD_INVALID and uses no try.</li>
 *   <li>The email or username taken meanwhile (FR-SU-13): nothing is saved, the sign-up ends, 409.</li>
 *   <li>Redis or the database down: 503. After a right code the code is used up; the person asks for a new one
 *       (the spec's accepted risk). The account committed but no session (decision D14 a): 503, and the person logs
 *       in; a retry gets 404, which the web app answers with Log in (account-api.yaml).</li>
 * </ul>
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class VerifyService {

    static final String METRIC = "signup.verified";

    private static final Logger log = LoggerFactory.getLogger(VerifyService.class);

    private final SignupStore store;
    private final AccountCreator accounts;
    private final SessionService sessions;
    private final MeterRegistry meters;
    private final Pattern codeForm;

    public VerifyService(SignupStore store, AccountCreator accounts, SessionService sessions,
            AccountSignupProperties settings, MeterRegistry meters) {
        this.store = store;
        this.accounts = accounts;
        this.sessions = sessions;
        this.meters = meters;
        this.codeForm = Pattern.compile("[0-9]{" + settings.code().length() + "}");
    }

    /** A signupId that is not a UUID names no sign-up: 404, as for resend (ACC-05 decision D3 a). */
    public AuthTokens verify(String signupId, String code) {
        if (code == null || !codeForm.matcher(code).matches()) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "code");
        }
        UUID id;
        try {
            id = UUID.fromString(signupId);
        } catch (IllegalArgumentException e) {
            throw refused("not_found", new SpartaException(ErrorCode.SIGNUP_NOT_FOUND));
        }
        PendingSignup signup = switch (store.verifyCode(id, SignupCodes.hash(id, code))) {
            case VerifyResult.Verified verified -> verified.signup();
            case VerifyResult.Wrong wrong -> throw refused("wrong", new SpartaException(ErrorCode.CODE_INVALID,
                    "code", Map.of("triesLeft", wrong.triesLeft())));
            case VerifyResult.Expired expired -> throw refused("expired",
                    new SpartaException(ErrorCode.CODE_EXPIRED, "code"));
            case VerifyResult.NotFound gone -> throw refused("not_found",
                    new SpartaException(ErrorCode.SIGNUP_NOT_FOUND));
            case VerifyResult.Replaced replaced -> throw refused("replaced",
                    new SpartaException(ErrorCode.SIGNUP_REPLACED));
        };
        User user = create(signup);
        store.endSignup(id, signup.username(), signup.email());
        Tokens tokens = sessions.create(user.getId(), Role.CUSTOMER, false);
        log.atInfo().addKeyValue("event", "signup.verified").addKeyValue("userId", user.getId())
                .addKeyValue("signupId", id).log("signup.verified");
        count("ok");
        return AuthTokens.of(tokens, user);
    }

    private User create(PendingSignup signup) {
        try {
            return accounts.create(signup);
        } catch (DataIntegrityViolationException e) {
            ErrorCode taken = AccountCreator.clash(e).orElseThrow(() -> e);
            store.endSignup(signup.signupId(), signup.username(), signup.email());
            log.atInfo().addKeyValue("event", "signup.taken").addKeyValue("signupId", signup.signupId())
                    .addKeyValue("reason", taken.name()).log("signup.taken");
            throw refused("taken", new SpartaException(taken));
        }
    }

    private SpartaException refused(String result, SpartaException e) {
        count(result);
        return e;
    }

    private void count(String result) {
        meters.counter(METRIC, "result", result).increment();
    }
}
