package com.sparta.account.signup;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.sparta.platform.conventions.Idempotent;

/**
 * POST /v1/signups (contracts/openapi/account-api.yaml#startSignup): public, reached through the gateway with its
 * per-IP limit (GW-03). The Idempotency-Key is required: the same key again within 24 h gets the stored reply and no
 * second email (AC-7). The record is in Redis, as start sign-up writes no database rows (CON-04).
 */
@RestController
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class SignupController {

    private final SignupService signups;
    private final ResendService resends;

    public SignupController(SignupService signups, ResendService resends) {
        this.signups = signups;
        this.resends = resends;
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
}
