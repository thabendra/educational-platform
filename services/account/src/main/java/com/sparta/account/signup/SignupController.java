package com.sparta.account.signup;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.sparta.account.session.AuthTokens;
import com.sparta.platform.conventions.Idempotent;

/**
 * POST /v1/signups (contracts/openapi/account-api.yaml#startSignup): public, reached through the gateway with its
 * per-IP limit (GW-03). The Idempotency-Key is required: the same key again within 24 h gets the stored reply and no
 * second email (AC-7). The record is in Redis, as start sign-up writes no database rows (CON-04).
 */
@RestController
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class SignupController {

    /** CodeRequest of account-api.yaml. The code is a secret: toString never shows it. */
    public record CodeRequest(String code) {

        @Override
        public String toString() {
            return "CodeRequest[code=<hidden>]";
        }
    }

    private final SignupService signups;
    private final ResendService resends;
    private final VerifyService verifies;

    public SignupController(SignupService signups, ResendService resends, VerifyService verifies) {
        this.signups = signups;
        this.resends = resends;
        this.verifies = verifies;
    }

    @PostMapping("/v1/signups")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Idempotent(scope = "account.startSignup", store = Idempotent.Store.REDIS)
    public CodeSent startSignup(@RequestBody SignupRequest body) {
        return signups.start(body);
    }

    /** No body; not idempotent: each accepted resend sends a code, and the 60 s cooldown limits them (ACC-05). */
    @PostMapping("/v1/signups/{signupId}/resend")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public CodeSent resendSignupCode(@PathVariable String signupId) {
        return resends.resend(signupId);
    }

    /**
     * Creates the customer, logs them in (no Remember me) and sends account.created (ACC-04). Not idempotent: the
     * code is single use, and a repeat after success is 404 (account-api.yaml).
     */
    @PostMapping("/v1/signups/{signupId}/verify")
    @ResponseStatus(HttpStatus.CREATED)
    public AuthTokens verifySignup(@PathVariable String signupId, @RequestBody CodeRequest body) {
        return verifies.verify(signupId, body.code());
    }
}
