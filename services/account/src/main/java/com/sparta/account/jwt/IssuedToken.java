package com.sparta.account.jwt;

import java.util.Objects;

/**
 * An access token just signed by {@link TokenIssuer}, and how long it lives (the reply's expiresInSec).
 * The token is a credential: {@link #toString()} never shows it (never_log: issued tokens).
 *
 * @param token        the signed JWT (header.payload.signature)
 * @param expiresInSec seconds until it expires: account.token.access-ttl-sec
 */
public record IssuedToken(String token, long expiresInSec) {

    public IssuedToken {
        Objects.requireNonNull(token, "token");
    }

    @Override
    public String toString() {
        return "IssuedToken[token=<hidden>, expiresInSec=" + expiresInSec + "]";
    }
}
