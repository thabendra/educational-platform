package com.sparta.account.session;

import java.util.UUID;

import com.sparta.account.jwt.Role;
import com.sparta.account.user.User;

/**
 * AuthTokens of contracts/openapi/common.yaml: what a new login gives (sign-up verify, ACC-04; login, ACC-06). The
 * session's tokens, who is logged in, and where the web app sends them. The tokens are credentials:
 * {@link #toString()} never shows them.
 */
public record AuthTokens(String accessToken, long accessTokenExpiresInSec, String refreshToken,
        long refreshTokenExpiresInSec, UserSummary user, Home home) {

    /** UserSummary of common.yaml: names for customers, the channel name for vendors, never the email. */
    public record UserSummary(UUID id, Role role, String username, String firstName, String lastName,
            String vendorName) {
    }

    /** Home of common.yaml: the first page after login (FR-LI-04). */
    public enum Home { CUSTOMER_DASHBOARD, VENDOR_DASHBOARD, ADMIN_HOME, CONTENT_RIGHTS }

    /** The reply for a new session of this user. */
    public static AuthTokens of(Tokens tokens, User user) {
        return new AuthTokens(tokens.access().token(), tokens.access().expiresInSec(), tokens.refreshToken(),
                tokens.refreshTokenExpiresInSec(), new UserSummary(user.getId(), user.getRole(), user.getUsername(),
                        user.getFirstName(), user.getLastName(), user.getVendorName()), home(user));
    }

    /** A vendor who hasn't accepted the content rights statement goes there first (FR-VM-11). */
    static Home home(User user) {
        return switch (user.getRole()) {
            case CUSTOMER -> Home.CUSTOMER_DASHBOARD;
            case VENDOR -> user.getRightsAcceptedAt() == null ? Home.CONTENT_RIGHTS : Home.VENDOR_DASHBOARD;
            case SUPER_ADMIN -> Home.ADMIN_HOME;
        };
    }

    @Override
    public String toString() {
        return "AuthTokens[accessToken=<hidden>, accessTokenExpiresInSec=" + accessTokenExpiresInSec
                + ", refreshToken=<hidden>, refreshTokenExpiresInSec=" + refreshTokenExpiresInSec + ", user="
                + user.id() + ", home=" + home + "]";
    }
}
