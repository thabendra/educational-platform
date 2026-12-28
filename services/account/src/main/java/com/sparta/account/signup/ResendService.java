package com.sparta.account.signup;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.sparta.account.user.UserRepository;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Resend sign-up code (ACC-05): the pending sign-up, the users table for its username (FR-SU-15), then resend_code
 * (the hold, the cooldown, the hourly limit, the 5 resends and the new code in one step), the email, 202. A failed
 * email gives the resend back (undo_resend): 503 EMAIL_UNAVAILABLE, the cooldown and the counts unchanged.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class ResendService {

    static final String METRIC = "signup.resend";

    private static final Logger log = LoggerFactory.getLogger(ResendService.class);

    private final UserRepository users;
    private final SignupStore store;
    private final SignupCodes codes;
    private final CodeEmail email;
    private final AccountSignupProperties.Code code;
    private final MeterRegistry meters;

    public ResendService(UserRepository users, SignupStore store, SignupCodes codes, CodeEmail email,
            AccountSignupProperties settings, MeterRegistry meters) {
        this.users = users;
        this.store = store;
        this.codes = codes;
        this.email = email;
        this.code = settings.code();
        this.meters = meters;
    }

    /** A signupId that is not a UUID names no sign-up: 404, as the contract has no 400 here (decision D3 a). */
    public CodeSent resend(String signupId) {
        UUID id;
        try {
            id = UUID.fromString(signupId);
        } catch (IllegalArgumentException e) {
            throw refused("not_found", new SpartaException(ErrorCode.SIGNUP_NOT_FOUND));
        }
        return resend(id);
    }

    CodeSent resend(UUID signupId) {
        SignupStore.Pending pending = store.pending(signupId)
                .orElseThrow(() -> refused("not_found", new SpartaException(ErrorCode.SIGNUP_NOT_FOUND)));
        if (pending.replaced()) {
            throw refused("replaced", new SpartaException(ErrorCode.SIGNUP_REPLACED));
        }
        if (users.usernameTaken(pending.username())) {
            throw taken();
        }
        String newCode = codes.newCode();
        int resendsDone = switch (store.resendCode(signupId, pending, SignupCodes.hash(signupId, newCode))) {
            case ResendResult.Sent sent -> sent.resendsDone();
            case ResendResult.NotFound gone -> throw refused("not_found",
                    new SpartaException(ErrorCode.SIGNUP_NOT_FOUND));
            case ResendResult.Replaced replaced -> throw refused("replaced",
                    new SpartaException(ErrorCode.SIGNUP_REPLACED));
            case ResendResult.UsernameTaken held -> throw taken();
            case ResendResult.TooSoon tooSoon -> throw refused("too_soon", new SpartaException(
                    ErrorCode.RESEND_TOO_SOON, null, Map.of("retryAfterSec", tooSoon.retryAfterSec())));
            case ResendResult.Limit limit -> throw refused("limited", new SpartaException(
                    ErrorCode.CODE_LIMIT, null, Map.of("retryAfterSec", limit.retryAfterSec())));
            // Waiting does not help here, only a new sign-up: no retryAfterSec (decision D2 a).
            case ResendResult.ResendsUsed used -> throw refused("limited", new SpartaException(ErrorCode.CODE_LIMIT));
        };
        Optional<String> failure = email.send(pending.email(), newCode);
        if (failure.isPresent()) {
            store.undoResend(signupId, pending.email());
            log.atWarn().addKeyValue("event", "signup.email_failed").addKeyValue("signupId", signupId)
                    .addKeyValue("sesError", failure.get()).log("signup.email_failed");
            throw refused("email_down", new SpartaException(ErrorCode.EMAIL_UNAVAILABLE));
        }
        log.atInfo().addKeyValue("event", "signup.code_resent").addKeyValue("signupId", signupId)
                .addKeyValue("emailDomain", SignupService.domainOf(pending.email())).log("signup.code_resent");
        count("ok");
        return new CodeSent(signupId, EmailMask.mask(pending.email()), code.ttlSec(), code.resendCooldownSec(),
                Math.max(0, code.resendsPerSignup() - resendsDone));
    }

    private SpartaException taken() {
        return refused("username_taken", new SpartaException(ErrorCode.USERNAME_TAKEN));
    }

    private SpartaException refused(String result, SpartaException e) {
        count(result);
        return e;
    }

    private void count(String result) {
        meters.counter(METRIC, "result", result).increment();
    }
}
