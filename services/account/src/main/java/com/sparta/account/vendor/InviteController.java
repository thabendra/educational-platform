package com.sparta.account.vendor;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.sparta.account.session.AuthTokens;
import com.sparta.account.vendor.InviteService.InviteInfo;

/**
 * POST /v1/invites/inspect and /v1/invites/accept (contracts/openapi/account-api.yaml, inspectInvite and
 * acceptInvite, ACC-15): public, reached through the gateway with its per-IP limit of 10 a minute (GW-03). The web
 * page reads the token from the link's fragment and sends it in the body, never in a URL (NFR-SE-18).
 *
 * <p>Inspect: 200 InviteInfo; 400 FIELD_INVALID; 404 INVITE_NOT_FOUND; 409 INVITE_USED; 410 INVITE_EXPIRED.
 * Accept: 200 AuthTokens; 400 FIELD_INVALID or PASSWORD_MISMATCH; 404; 409; 410; 503 when Account Redis can't start the
 * session (the password is set then: the vendor logs in). Neither is idempotent: the link is single use.
 */
@RestController
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class InviteController {

    /** InviteTokenRequest of account-api.yaml. The token is secret: toString never shows it. */
    public record TokenRequest(String token) {

        @Override
        public String toString() {
            return "TokenRequest[token=<hidden>]";
        }
    }

    /** InviteAcceptRequest of account-api.yaml. The token and the passwords are secret: toString shows none. */
    public record AcceptRequest(String token, String password, String passwordConfirm) {

        @Override
        public String toString() {
            return "AcceptRequest[<hidden>]";
        }
    }

    private final InviteService invites;

    public InviteController(InviteService invites) {
        this.invites = invites;
    }

    @PostMapping("/v1/invites/inspect")
    public InviteInfo inspectInvite(@RequestBody TokenRequest body) {
        return invites.inspect(body.token());
    }

    @PostMapping("/v1/invites/accept")
    public AuthTokens acceptInvite(@RequestBody AcceptRequest body) {
        return invites.accept(body.token(), body.password(), body.passwordConfirm());
    }
}
