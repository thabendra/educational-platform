package com.sparta.account.jwt;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;

import com.sparta.account.jwt.SigningKey.State;

/**
 * An immutable snapshot of the signing key set (ACC-01, §8.5), as read from the secret and checked by
 * {@link KeySetParser}: exactly one CURRENT key (with its private key), and at most one NEXT and one PREVIOUS.
 * A refresh swaps the whole snapshot at once, so the signer and the JWKS always come from the same set.
 */
public final class KeySet {

    private final SigningKey current;
    private final SigningKey next;
    private final SigningKey previous;

    KeySet(SigningKey current, SigningKey next, SigningKey previous) {
        this.current = Objects.requireNonNull(current, "current");
        this.next = next;
        this.previous = previous;
        check(current, State.CURRENT);
        check(next, State.NEXT);
        check(previous, State.PREVIOUS);
        if (!current.hasPrivateKey()) {
            throw new IllegalArgumentException("the CURRENT key has no private key");
        }
    }

    private static void check(SigningKey key, State state) {
        if (key != null && key.state() != state) {
            throw new IllegalArgumentException(key.kid() + " is " + key.state() + ", not " + state);
        }
    }

    /** The key Account signs with. */
    public SigningKey current() {
        return current;
    }

    /** The key published ahead of rotation step 2, if any. */
    public Optional<SigningKey> next() {
        return Optional.ofNullable(next);
    }

    /** The key signed with before the last rotation, if any. */
    public Optional<SigningKey> previous() {
        return Optional.ofNullable(previous);
    }

    /** Every key, in the order NEXT, CURRENT, PREVIOUS. */
    public List<SigningKey> keys() {
        return Stream.of(next, current, previous).filter(Objects::nonNull).toList();
    }

    /** The public keys of NEXT, CURRENT and PREVIOUS: what GET /.well-known/jwks.json publishes. */
    public JWKSet publicJwks() {
        return new JWKSet(keys().stream().map(key -> (JWK) key.publicJwk().toPublicJWK()).toList());
    }

    /** Kids and states only: no key material. */
    @Override
    public String toString() {
        return "KeySet" + keys().stream().map(key -> key.state() + "=" + key.kid()).toList();
    }
}
