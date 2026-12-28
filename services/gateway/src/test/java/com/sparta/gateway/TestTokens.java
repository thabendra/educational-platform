package com.sparta.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;

import java.security.KeyPair;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;

/**
 * Valid access tokens for the gateway's tests (GW-02): one test key pair, made in memory, served as Account's JWKS
 * by the stub service. Tokens have Account's form (TokenCheckerTest#header, #claims).
 */
final class TestTokens {

    static final String KID = "01a2b811-0000-7000-8000-00000000000a";
    static final UUID USER = UUID.fromString("01a2b811-2222-7222-8222-222222222222");
    static final KeyPair PAIR = TokenCheckerTest.pair();
    static final RSAKey PUBLIC = new RSAKey.Builder((RSAPublicKey) PAIR.getPublic()).keyID(KID)
            .keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.RS256).build();

    private TestTokens() {
    }

    /** "Bearer " and a CUSTOMER token valid for 60 s. */
    static String bearer() {
        return "Bearer " + token(USER, "CUSTOMER", Instant.now().getEpochSecond() + 60);
    }

    static String token(UUID user, String role, long exp) {
        Map<String, Object> claims = TokenCheckerTest.claims(exp);
        claims.put("sub", user.toString());
        claims.put("role", role);
        Map<String, Object> header = TokenCheckerTest.header();
        header.put("kid", KID);
        return TokenCheckerTest.sign(PAIR, header, claims);
    }

    /**
     * The stub serves the test key to the gateway's own fetches (by their User-Agent: a client's GET of the JWKS
     * route still reaches the stub's other replies), and the gateway fetches it now.
     */
    static void serveKeys(WireMockServer stub, JwksKeys keys) {
        stub.stubFor(get(JwksKeys.PATH).withHeader("User-Agent", equalTo(JwksKeys.USER_AGENT)).atPriority(1)
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/jwk-set+json")
                        .withBody(new JWKSet(PUBLIC).toString(true))));
        for (int tries = 0; !Boolean.TRUE.equals(keys.fetch().block()); tries++) {
            // fetch() joins a fetch already going on: the timer's retry may have started before the stub above
            if (tries == 2) {
                throw new IllegalStateException("the gateway did not take the test key");
            }
        }
    }
}
