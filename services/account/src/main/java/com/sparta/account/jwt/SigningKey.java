package com.sparta.account.jwt;

import java.security.interfaces.RSAPrivateKey;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import com.nimbusds.jose.jwk.RSAKey;

/**
 * One key of the signing key set (ACC-01, §8.5): an RSA 2048 key pair with its kid (a UUIDv7) and its place in the
 * rotation. Account signs with the CURRENT key only; NEXT is published ahead so token checkers know it before it is
 * used, PREVIOUS stays published while tokens signed with it live.
 *
 * @param kid        the key id, also in every token's header and in the JWKS
 * @param state      its place in the rotation
 * @param publicJwk  the public key as published in the JWKS (kty, n, e, kid, alg, use only)
 * @param privateKey the private key: always for CURRENT and NEXT; PREVIOUS keeps it only from rotation step 2 to
 *                   step 3 and never signs with it; {@code null} when absent. Never logged, never published.
 * @param createdAt  when the key was made (the key-age reminder reads it)
 */
public record SigningKey(UUID kid, State state, RSAKey publicJwk, RSAPrivateKey privateKey, Instant createdAt) {

    /** The key's place in the rotation (§8.5): at most one key per state. */
    public enum State { NEXT, CURRENT, PREVIOUS }

    public SigningKey {
        Objects.requireNonNull(kid, "kid");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(publicJwk, "publicJwk");
        Objects.requireNonNull(createdAt, "createdAt");
        if (publicJwk.isPrivate()) {
            throw new IllegalArgumentException("publicJwk of " + kid + " holds private parts");
        }
    }

    public boolean hasPrivateKey() {
        return privateKey != null;
    }

    /** Names the key only: no key material, so a key can be logged safely. */
    @Override
    public String toString() {
        return "SigningKey[kid=" + kid + ", state=" + state + ", createdAt=" + createdAt
                + (hasPrivateKey() ? ", with its private key" : "") + "]";
    }
}
