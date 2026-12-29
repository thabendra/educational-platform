package com.sparta.account.login;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.sparta.account.session.AuthTokens;

/**
 * POST /v1/auth/login (contracts/openapi/account-api.yaml#login, ACC-06): public, reached through the gateway with its
 * per-IP login limit (20 / min, GW-03). The password travels only in this body, never in a URL or a log.
 *
 * <p>200 AuthTokens; 400 FIELD_INVALID; 401 INVALID_CREDENTIALS; 403 ACCOUNT_SUSPENDED; 429 ACCOUNT_LOCKED with
 * details.retryAfterSec; 503 SERVICE_UNAVAILABLE.
 */
@RestController
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class LoginController {

    /** LoginRequest of account-api.yaml. The password is a secret and the email private: toString shows neither. */
    public record LoginRequest(String email, String password, Boolean rememberMe) {

        @Override
        public String toString() {
            return "LoginRequest[email=<hidden>, password=<hidden>, rememberMe=" + rememberMe + "]";
        }
    }

    private final LoginService logins;

    public LoginController(LoginService logins) {
        this.logins = logins;
    }

    @PostMapping("/v1/auth/login")
    public AuthTokens login(@RequestBody LoginRequest body) {
        return logins.login(body.email(), body.password(), Boolean.TRUE.equals(body.rememberMe()));
    }
}
