package com.sparta.account.signup;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.sparta.account.password.PasswordHasher;
import com.sparta.account.user.UserRepository;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.id.Ids;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Start sign-up (ACC-03 main flow): check the form, check the users table, hash the password, hold the username,
 * store the pending sign-up with its code (send_code), email the code, reply 202. Nothing goes into the database:
 * the account is made when the code is typed (ACC-04). Only customers sign up (FR-SU-11): no role is read.
 *
 * <p>Whatever stops the request after the username hold lets the hold go; a failed email also gives the send back
 * to the limits (undo_send), so AC-5's hourly count is unchanged.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class SignupService {

    static final String METRIC = "signup.started";

    private static final Logger log = LoggerFactory.getLogger(SignupService.class);

    private final SignupRules rules;
    private final UserRepository users;
    private final PasswordHasher hasher;
    private final SignupStore store;
    private final SignupCodes codes;
    private final CodeEmail email;
    private final AccountSignupProperties.Code code;
    private final MeterRegistry meters;

    public SignupService(SignupRules rules, UserRepository users, PasswordHasher hasher, SignupStore store,
            SignupCodes codes, CodeEmail email, AccountSignupProperties settings, MeterRegistry meters) {
        this.rules = rules;
        this.users = users;
        this.hasher = hasher;
        this.store = store;
        this.codes = codes;
        this.email = email;
        this.code = settings.code();
        this.meters = meters;
    }

    public CodeSent start(SignupRequest request) {
        rules.check(request);
        if (users.emailTaken(request.email())) {
            throw refused("email_taken", new SpartaException(ErrorCode.EMAIL_ALREADY_REGISTERED, "email"));
        }
        if (users.usernameTaken(request.username())) {
            throw refused("username_taken", new SpartaException(ErrorCode.USERNAME_TAKEN, "username"));
        }
        String passwordHash = hasher.hash(request.password());
        UUID signupId = Ids.newId();
        if (!store.holdUsername(request.username(), request.email(), signupId)) {
            throw refused("username_taken", new SpartaException(ErrorCode.USERNAME_TAKEN, "username"));
        }
        boolean sent = false;
        try {
            send(request, signupId, passwordHash);
            sent = true;
        } finally {
            if (!sent) {
                store.releaseUsername(request.username(), signupId);
            }
        }
        log.atInfo().addKeyValue("event", "signup.started").addKeyValue("signupId", signupId)
                .addKeyValue("emailDomain", domainOf(request.email())).log("signup.started");
        count("ok");
        return new CodeSent(signupId, EmailMask.mask(request.email()), code.ttlSec(), code.resendCooldownSec(),
                code.resendsPerSignup());
    }

    private void send(SignupRequest request, UUID signupId, String passwordHash) {
        String newCode = codes.newCode();
        PendingSignup pending = new PendingSignup(signupId, request.firstName(), request.lastName(),
                request.username(), request.email(), passwordHash);
        switch (store.sendCode(pending, SignupCodes.hash(signupId, newCode))) {
            case SendResult.TooSoon tooSoon -> throw refused("limited", new SpartaException(
                    ErrorCode.RESEND_TOO_SOON, null, Map.of("retryAfterSec", tooSoon.retryAfterSec())));
            case SendResult.Limit limit -> throw refused("limited", new SpartaException(
                    ErrorCode.CODE_LIMIT, null, Map.of("retryAfterSec", limit.retryAfterSec())));
            case SendResult.Sent sentNow -> {
                // stored: now the email
            }
        }
        Optional<String> failure = email.send(request.email(), newCode);
        if (failure.isPresent()) {
            store.undoSend(signupId, request.email());
            log.atWarn().addKeyValue("event", "signup.email_failed").addKeyValue("signupId", signupId)
                    .addKeyValue("sesError", failure.get()).log("signup.email_failed");
            throw refused("email_down", new SpartaException(ErrorCode.EMAIL_UNAVAILABLE));
        }
    }

    private SpartaException refused(String result, SpartaException e) {
        count(result);
        return e;
    }

    private void count(String result) {
        meters.counter(METRIC, "result", result).increment();
    }

    /** The part after the last @: logs carry the domain, never the address (PLT-08). */
    static String domainOf(String email) {
        return email.substring(email.lastIndexOf('@') + 1).toLowerCase(Locale.ROOT);
    }
}
