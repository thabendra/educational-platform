package com.sparta.account.reset;

import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.sparta.account.reset.ResetStore.VerifyAnswer;
import com.sparta.account.session.RefreshTokens;
import com.sparta.account.signup.AccountSignupProperties;
import com.sparta.account.signup.SignupCodes;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Password reset, verify the code (ACC-09, FR-FP-03, FR-FP-04, FR-FP-11, FR-FP-12): the code's form first (no try
 * used), then the resetId, then verify_reset, which checks the code and stores the new reset token's hash in one
 * atomic step (decisions D39 a, D42 a). The token has the refresh token's form (decision D40 a): 256 random bits,
 * only its SHA-256 kept.
 *
 * <p>A decoy reset answers like a real one, CODE_INVALID then CODE_EXPIRED (FR-FP-02): its hash is random. Account
 * Redis down or slow: 503 SERVICE_UNAVAILABLE (the error handler). Never logged: the code or the token.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class ResetVerifyService {

    /** account_reset_verified_total{result=ok|wrong|expired|not_found|replaced|used}. */
    static final String METRIC = "account.reset.verified";

    private static final Logger log = LoggerFactory.getLogger(ResetVerifyService.class);

    private final ResetStore store;
    private final RefreshTokens tokens;
    private final MeterRegistry meters;
    private final Pattern codeForm;
    private final int tokenTtlSec;

    public ResetVerifyService(ResetStore store, RefreshTokens tokens, AccountSignupProperties settings,
            AccountResetProperties resets, MeterRegistry meters) {
        this.store = store;
        this.tokens = tokens;
        this.meters = meters;
        this.codeForm = Pattern.compile("[0-9]{" + settings.code().length() + "}");
        this.tokenTtlSec = resets.reset().tokenTtlSec();
    }

    /** A resetId that is not a UUID names no reset: 404, as the contract has no 400 for the path. */
    public ResetToken verify(String resetId, String code) {
        if (code == null || !codeForm.matcher(code).matches()) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "code");
        }
        UUID id;
        try {
            id = UUID.fromString(resetId);
        } catch (IllegalArgumentException e) {
            throw refused("not_found", new SpartaException(ErrorCode.RESET_NOT_FOUND));
        }
        String token = tokens.newToken();
        switch (store.verify(id, SignupCodes.hash(id, code), RefreshTokens.hash(token))) {
            case VerifyAnswer.Verified verified -> {
                log.atInfo().addKeyValue("event", "reset.verified").addKeyValue("resetId", id).log("reset.verified");
                count("ok");
                return new ResetToken(token, tokenTtlSec);
            }
            case VerifyAnswer.Wrong wrong -> throw refused("wrong", new SpartaException(ErrorCode.CODE_INVALID,
                    "code", Map.of("triesLeft", wrong.triesLeft())));
            case VerifyAnswer.Expired expired -> throw refused("expired",
                    new SpartaException(ErrorCode.CODE_EXPIRED, "code"));
            case VerifyAnswer.NotFound gone -> throw refused("not_found",
                    new SpartaException(ErrorCode.RESET_NOT_FOUND));
            case VerifyAnswer.Replaced replaced -> throw refused("replaced",
                    new SpartaException(ErrorCode.CODE_REPLACED));
            case VerifyAnswer.Used used -> throw refused("used", new SpartaException(ErrorCode.CODE_ALREADY_USED));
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
