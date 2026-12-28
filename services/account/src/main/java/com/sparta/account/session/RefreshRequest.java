package com.sparta.account.session;

/**
 * The body of POST /v1/auth/refresh (RefreshRequest of account-api.yaml). An unknown field is a 400 FIELD_INVALID
 * before this is built (the platform's REST request mapper); {@link RefreshController} checks the two values.
 *
 * <p>Never logged: {@link #toString()} leaves out the refresh token (NFR-SE-10, NFR-SE-18).
 *
 * @param refreshToken the session's current refresh token: 43 base64url characters
 * @param active       whether the user did something, a video played or an upload ran since the last refresh
 */
public record RefreshRequest(String refreshToken, Boolean active) {

    @Override
    public String toString() {
        return "RefreshRequest[refreshToken=<hidden>, active=" + active + "]";
    }
}
