package com.sparta.account.jwt;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Objects;
import java.util.UUID;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Signs access tokens (ACC-01, §8.5, NFR-SE-19): header {alg RS256, kid, typ JWT}, payload exactly {sub, role, exp},
 * exp = now + account.token.access-ttl-sec. Always with the CURRENT key of the key set in use, read for each token,
 * so the first token after a refresh already carries the new key; NEXT and PREVIOUS never sign.
 * Used by login and refresh (ACC-02, ACC-06). Counts account_tokens_issued_total; a token is never logged.
 * Off in migrate-only mode, like {@link KeySetLoader}.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public final class TokenIssuer {

    private final KeySetLoader keys;
    private final Duration accessTtl;
    private final Clock clock;
    private final Counter issued;

    public TokenIssuer(KeySetLoader keys, AccountJwtProperties properties, MeterRegistry meters,
            ObjectProvider<Clock> clock) {
        this.keys = keys;
        this.accessTtl = properties.accessTtl();
        this.clock = clock.getIfAvailable(Clock::systemUTC);
        this.issued = Counter.builder("account.tokens.issued").description("Access tokens signed")
                .register(meters);
    }

    /** A signed access token for this user and role, and its life in seconds. */
    public IssuedToken issue(UUID userId, Role role) {
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(role, "role");
        SigningKey key = keys.current().current();
        long exp = clock.instant().plus(accessTtl).getEpochSecond();
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(userId.toString())
                .claim("role", role.name())
                .expirationTime(Date.from(Instant.ofEpochSecond(exp)))
                .build();
        JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.kid().toString())
                .type(JOSEObjectType.JWT).build();
        SignedJWT jwt = new SignedJWT(header, claims);
        try {
            jwt.sign(new RSASSASigner(key.privateKey()));
        } catch (JOSEException e) {   // no cause: nothing about the key may reach a log
            throw new IllegalStateException("signing the access token with key " + key.kid() + " failed");
        }
        issued.increment();
        return new IssuedToken(jwt.serialize(), accessTtl.toSeconds());
    }
}
