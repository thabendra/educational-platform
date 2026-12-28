package com.sparta.account.session;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * POST /v1/auth/refresh (contracts/openapi/account-api.yaml#refresh, ACC-02): public, the refresh token is the
 * credential, reached through the gateway with its general per-IP limit (GW-03). For the web app the caller is its
 * web server, which keeps the refresh token (CR-27). The token travels only in this body, never in a URL or a log.
 *
 * <p>200 RefreshedTokens; 400 FIELD_INVALID; 401 SESSION_EXPIRED or REFRESH_TOKEN_REUSED; 403 ACCOUNT_SUSPENDED;
 * 503 SERVICE_UNAVAILABLE when Account Redis or the database can't answer.
 */
@RestController
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class RefreshController {

    /** RefreshedTokens of account-api.yaml. */
    public record RefreshedTokens(String accessToken, long accessTokenExpiresInSec, String refreshToken,
            long refreshTokenExpiresInSec) {

        @Override
        public String toString() {
            return "RefreshedTokens[accessToken=<hidden>, accessTokenExpiresInSec=" + accessTokenExpiresInSec
                    + ", refreshToken=<hidden>, refreshTokenExpiresInSec=" + refreshTokenExpiresInSec + "]";
        }
    }

    private final SessionService sessions;

    public RefreshController(SessionService sessions) {
        this.sessions = sessions;
    }

    @PostMapping("/v1/auth/refresh")
    public RefreshedTokens refresh(@RequestBody RefreshRequest body) {
        if (!RefreshTokens.isWellFormed(body.refreshToken())) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "refreshToken");
        }
        if (body.active() == null) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "active");
        }
        Tokens tokens = sessions.refresh(body.refreshToken(), body.active());
        return new RefreshedTokens(tokens.access().token(), tokens.access().expiresInSec(), tokens.refreshToken(),
                tokens.refreshTokenExpiresInSec());
    }
}
