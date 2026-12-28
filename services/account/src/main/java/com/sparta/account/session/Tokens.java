package com.sparta.account.session;

import java.util.Objects;

import com.sparta.account.jwt.IssuedToken;

/**
 * What a new session or a refresh gives the caller (RefreshedTokens of account-api.yaml): an access token (ACC-01)
 * and a new refresh token with their lives. Both are credentials: {@link #toString()} never shows them.
 *
 * @param access                   the signed access token and its expiresInSec
 * @param refreshToken             the new refresh token (43 characters)
 * @param refreshTokenExpiresInSec seconds the session lives unless a refresh extends it
 */
public record Tokens(IssuedToken access, String refreshToken, long refreshTokenExpiresInSec) {

    public Tokens {
        Objects.requireNonNull(access, "access");
        Objects.requireNonNull(refreshToken, "refreshToken");
    }

    @Override
    public String toString() {
        return "Tokens[access=" + access + ", refreshToken=<hidden>, refreshTokenExpiresInSec="
                + refreshTokenExpiresInSec + "]";
    }
}
