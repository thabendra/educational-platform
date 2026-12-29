package com.sparta.account.logout;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.sparta.account.logout.LogoutService.Caller;

/**
 * POST /v1/auth/logout and POST /v1/auth/logout-all (contracts/openapi/account-api.yaml#logout, #logoutAll, ACC-07):
 * bearer routes, so the gateway checked the access token and sent X-User-Id and X-Role (GW-02). The refresh token
 * travels only in the body, never in a URL or a log.
 *
 * <p>204; 400 FIELD_INVALID (logout); 401 UNAUTHENTICATED; 409 UPLOAD_IN_PROGRESS; 503 SERVICE_UNAVAILABLE.
 */
@RestController
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class LogoutController {

    static final String USER = "X-User-Id";
    static final String ROLE = "X-Role";

    /** RefreshRequestNoActive of account-api.yaml. The refresh token is a secret: toString leaves it out. */
    public record LogoutRequest(String refreshToken) {

        @Override
        public String toString() {
            return "LogoutRequest[refreshToken=<hidden>]";
        }
    }

    private final LogoutService logouts;

    public LogoutController(LogoutService logouts) {
        this.logouts = logouts;
    }

    @PostMapping("/v1/auth/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(@RequestHeader(name = USER, required = false) String userId,
            @RequestHeader(name = ROLE, required = false) String role,
            @RequestBody(required = false) LogoutRequest body) {
        Caller caller = Caller.of(userId, role);   // who first: a call without the gateway is 401, never 400
        logouts.logout(caller, body == null ? null : body.refreshToken());
    }

    @PostMapping("/v1/auth/logout-all")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logoutAll(@RequestHeader(name = USER, required = false) String userId,
            @RequestHeader(name = ROLE, required = false) String role) {
        logouts.logoutAll(Caller.of(userId, role));
    }
}
