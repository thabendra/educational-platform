package com.sparta.account.reset;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.sparta.account.session.AuthTokens;
import com.sparta.account.signup.SignupController.CodeRequest;
import com.sparta.platform.conventions.Idempotent;

/**
 * POST /v1/password-resets, its resend (contracts/openapi/account-api.yaml, startPasswordReset and
 * resendPasswordResetCode, ACC-08) and its verify (verifyPasswordReset, ACC-09): public, reached through the gateway
 * with its per-IP limit of public forms (GW-03).
 *
 * <p>Start: 202 ResetStarted for every well-formed email (FR-FP-02), 400 FIELD_INVALID. The Idempotency-Key is
 * required: the same key again within 24 h gets the stored reply and no second code (decision D36 a). Its record is
 * in the database's idempotency_record, not in Account Redis: the 202 still goes out while Redis is down (the spec's
 * alternative flow, decided 2026-12-29).
 * Resend: 202 ResetStarted, 404 RESET_NOT_FOUND, 429 RESEND_TOO_SOON (details.retryAfterSec) or CODE_LIMIT.
 * Verify: 200 ResetToken; 400 FIELD_INVALID, CODE_INVALID (details.triesLeft) or CODE_EXPIRED; 404 RESET_NOT_FOUND;
 * 409 CODE_ALREADY_USED; 410 CODE_REPLACED; 503 SERVICE_UNAVAILABLE.
 * Complete (completePasswordReset, ACC-10): 200 AuthTokens; 400 FIELD_INVALID, PASSWORD_MISMATCH or
 * PASSWORD_SAME_AS_CURRENT; 401 RESET_TOKEN_INVALID; 403 ACCOUNT_SUSPENDED; 404 RESET_NOT_FOUND; 503.
 */
@RestController
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class ResetController {

    /** EmailRequest of account-api.yaml. The email is private: toString never shows it. */
    public record EmailRequest(String email) {

        @Override
        public String toString() {
            return "EmailRequest[email=<hidden>]";
        }
    }

    /** ResetCompleteRequest of account-api.yaml. The token and the passwords are secret: toString shows none. */
    public record CompleteRequest(String resetToken, String newPassword, String newPasswordConfirm) {

        @Override
        public String toString() {
            return "CompleteRequest[<hidden>]";
        }
    }

    private final ResetService resets;
    private final ResetVerifyService verifies;
    private final ResetCompleteService completes;

    public ResetController(ResetService resets, ResetVerifyService verifies, ResetCompleteService completes) {
        this.resets = resets;
        this.verifies = verifies;
        this.completes = completes;
    }

    @PostMapping("/v1/password-resets")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Idempotent(scope = "account.startPasswordReset")
    public ResetStarted startPasswordReset(@RequestBody EmailRequest body) {
        return resets.start(body.email());
    }

    /** No body; not idempotent: each accepted resend sends a code, and the 60 s cooldown limits them. */
    @PostMapping("/v1/password-resets/{resetId}/resend")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public ResetStarted resendPasswordResetCode(@PathVariable String resetId) {
        return resets.resend(resetId);
    }

    /** Not idempotent: the code is single use, and a repeat after success is 409 CODE_ALREADY_USED (FR-FP-11). */
    @PostMapping("/v1/password-resets/{resetId}/verify")
    public ResetToken verifyPasswordReset(@PathVariable String resetId, @RequestBody CodeRequest body) {
        return verifies.verify(resetId, body.code());
    }

    /** Not idempotent: the token is single use, and a repeat after success is 401 RESET_TOKEN_INVALID. */
    @PostMapping("/v1/password-resets/{resetId}/complete")
    public AuthTokens completePasswordReset(@PathVariable String resetId, @RequestBody CompleteRequest body) {
        return completes.complete(resetId, body.resetToken(), body.newPassword(), body.newPasswordConfirm());
    }
}
