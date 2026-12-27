package com.sparta.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.util.Base64URL;
import com.sparta.gateway.TokenChecker.Accepted;
import com.sparta.gateway.TokenChecker.Reason;
import com.sparta.gateway.TokenChecker.Rejected;
import com.sparta.gateway.TokenChecker.Unverified;

/**
 * The token rules (GW-02) with hand-made tokens. The test key pairs are made here, in memory, for the tests only
 * (the spec's "test key pair in test resources": a key file in git would be a key in git).
 */
class TokenCheckerTest {

    static final Instant NOW = Instant.parse("2026-12-27T12:00:00Z");
    static final KeyPair PAIR = pair();
    static final KeyPair OTHER = pair();
    static final String KID = "01a2b811-0000-7000-8000-000000000001";
    static final UUID USER = UUID.fromString("01a2b811-1111-7111-8111-111111111111");

    final TokenChecker checker = new TokenChecker(new JwtProperties.Jwt(5, 900), Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void aTokenOfAccountsFormIsAccepted() {
        String token = sign(PAIR, header(), claims(NOW.getEpochSecond() + 60));

        TokenChecker.Result result = check(token, PAIR);

        assertThat(result).isEqualTo(new Accepted(USER, "CUSTOMER", NOW.getEpochSecond() + 60));
    }

    @ParameterizedTest
    @ValueSource(strings = {"CUSTOMER", "VENDOR", "SUPER_ADMIN"})
    void eachRoleIsAccepted(String role) {
        Map<String, Object> claims = claims(NOW.getEpochSecond() + 60);
        claims.put("role", role);

        assertThat(check(sign(PAIR, header(), claims), PAIR)).isInstanceOf(Accepted.class)
                .extracting(r -> ((Accepted) r).role()).isEqualTo(role);
    }

    // ── read: the header and the token's form ─────────────────────────────────

    @Test
    void noHeaderIsMissing() {
        assertThat(checker.read(List.of())).isEqualTo(new Rejected(Reason.MISSING));
        assertThat(checker.read(null)).isEqualTo(new Rejected(Reason.MISSING));
    }

    @Test
    void twoHeadersAreMalformed() {
        String token = sign(PAIR, header(), claims(NOW.getEpochSecond() + 60));

        assertThat(checker.read(List.of("Bearer " + token, "Bearer " + token))).isEqualTo(new Rejected(Reason.MALFORMED));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "Bearer", "Bearer ", "bearer x.y.z", "Basic dXNlcjpwYXNz", "Bearer  a.b.c",
            "Bearer a.b.c ", "Bearer a.b", "Bearer a.b.c.d", "Bearer a.b.c d.e.f", "Bearer a+b.c.d", "Token a.b.c"})
    void anythingButOneBearerTokenIsMalformed(String value) {
        assertThat(checker.read(List.of(value))).isEqualTo(new Rejected(Reason.MALFORMED));
    }

    @Test
    void aTokenOverOneKilobyteIsTooLong() {
        Map<String, Object> header = header();
        header.put("x", "y".repeat(TokenChecker.MAX_TOKEN_CHARS));

        assertThat(checker.read(List.of("Bearer " + sign(PAIR, header, claims(NOW.getEpochSecond() + 60)))))
                .isEqualTo(new Rejected(Reason.TOO_LONG));
        assertThat(checker.read(List.of("Bearer " + "a".repeat(TokenChecker.MAX_TOKEN_CHARS + 1))))
                .isEqualTo(new Rejected(Reason.TOO_LONG));
    }

    @Test
    void aTokenOfExactlyOneKilobyteIsRead() {
        String token = sign(PAIR, header(), claims(NOW.getEpochSecond() + 60));
        Map<String, Object> header = header();
        header.put("x", "");
        int base = sign(PAIR, header, claims(NOW.getEpochSecond() + 60)).length();
        int room = TokenChecker.MAX_TOKEN_CHARS - base;
        header.put("x", "y".repeat(room * 3 / 4));   // base64url makes 4 characters of every 3 bytes
        String padded = sign(PAIR, header, claims(NOW.getEpochSecond() + 60));

        assertThat(token.length()).isLessThan(TokenChecker.MAX_TOKEN_CHARS);
        assertThat(padded.length()).isLessThanOrEqualTo(TokenChecker.MAX_TOKEN_CHARS);
        assertThat(checker.read(List.of("Bearer " + padded))).isInstanceOf(Unverified.class);
    }

    @Test
    void algNoneIsRefusedAsAlg() {
        String unsigned = b64(Map.of("alg", "none", "kid", KID)) + "." + b64(claims(NOW.getEpochSecond() + 60)) + ".";

        assertThat(checker.read(List.of("Bearer " + unsigned))).isEqualTo(new Rejected(Reason.ALG));
        String withSignature = b64(Map.of("alg", "none", "kid", KID)) + "." + b64(claims(NOW.getEpochSecond() + 60))
                + ".c2ln";
        assertThat(checker.read(List.of("Bearer " + withSignature))).isEqualTo(new Rejected(Reason.ALG));
    }

    @Test
    void hs256SignedWithThePublicKeyIsRefusedAsAlg() throws JOSEException {   // the classic key confusion attack
        byte[] secret = PAIR.getPublic().getEncoded();
        JWSObject jws = new JWSObject(new JWSHeader.Builder(JWSAlgorithm.HS256).keyID(KID).build(),
                new Payload(claims(NOW.getEpochSecond() + 60)));
        jws.sign(new MACSigner(secret));

        assertThat(checker.read(List.of("Bearer " + jws.serialize()))).isEqualTo(new Rejected(Reason.ALG));
    }

    @ParameterizedTest
    @ValueSource(strings = {"RS384", "RS512", "PS256", "ES256", "rs256"})
    void anyAlgButRs256IsRefused(String alg) {
        Map<String, Object> header = header();
        header.put("alg", alg);
        String token = b64(header) + "." + b64(claims(NOW.getEpochSecond() + 60)) + ".c2ln";

        assertThat(checker.read(List.of("Bearer " + token))).isEqualTo(new Rejected(Reason.ALG));
    }

    @Test
    void noKidOrAnEmptyOneIsRefusedAsKid() {
        Map<String, Object> header = header();
        header.remove("kid");
        assertThat(checker.read(List.of("Bearer " + sign(PAIR, header, claims(NOW.getEpochSecond() + 60)))))
                .isEqualTo(new Rejected(Reason.KID));
        header.put("kid", " ");
        assertThat(checker.read(List.of("Bearer " + sign(PAIR, header, claims(NOW.getEpochSecond() + 60)))))
                .isEqualTo(new Rejected(Reason.KID));
        header.put("kid", 7);
        assertThat(checker.read(List.of("Bearer " + sign(PAIR, header, claims(NOW.getEpochSecond() + 60)))))
                .isEqualTo(new Rejected(Reason.KID));
    }

    @Test
    void aHeaderThatIsNotJsonIsMalformed() {
        String token = Base64URL.encode("not json").toString() + "." + b64(claims(NOW.getEpochSecond() + 60)) + ".c2ln";

        assertThat(checker.read(List.of("Bearer " + token))).isEqualTo(new Rejected(Reason.MALFORMED));
    }

    @Test
    void readGivesTheKidToFindTheKeyBy() {
        String token = sign(PAIR, header(), claims(NOW.getEpochSecond() + 60));

        assertThat(checker.read(List.of("Bearer " + token))).isInstanceOf(Unverified.class)
                .extracting(r -> ((Unverified) r).kid()).isEqualTo(KID);
    }

    // ── verify: the signature, then the claims ────────────────────────────────

    @Test
    void anEmptySignatureIsRefusedAsSignature() {
        String[] parts = sign(PAIR, header(), claims(NOW.getEpochSecond() + 60)).split("\\.");

        assertThat(check(parts[0] + "." + parts[1] + ".", PAIR)).isEqualTo(new Rejected(Reason.SIGNATURE));
    }

    @Test
    void anotherKeysSignatureIsRefused() {
        assertThat(check(sign(OTHER, header(), claims(NOW.getEpochSecond() + 60)), PAIR))
                .isEqualTo(new Rejected(Reason.SIGNATURE));
    }

    @Test
    void aChangedPayloadIsRefusedAsSignature() {
        String token = sign(PAIR, header(), claims(NOW.getEpochSecond() + 60));
        Map<String, Object> admin = claims(NOW.getEpochSecond() + 60);
        admin.put("role", "SUPER_ADMIN");
        String[] parts = token.split("\\.");
        String changed = parts[0] + "." + b64(admin) + "." + parts[2];

        assertThat(check(changed, PAIR)).isEqualTo(new Rejected(Reason.SIGNATURE));
    }

    @Test
    void badClaimsAreRefusedOnlyWhenTheSignatureIsGood() {   // a forged token with bad claims says only "signature"
        Map<String, Object> claims = claims(NOW.getEpochSecond() + 60);
        claims.put("email", "a@b.example");

        assertThat(check(sign(OTHER, header(), claims), PAIR)).isEqualTo(new Rejected(Reason.SIGNATURE));
        assertThat(check(sign(PAIR, header(), claims), PAIR)).isEqualTo(new Rejected(Reason.CLAIMS));
    }

    @Test
    void anExtraOrMissingClaimIsRefused() {
        Map<String, Object> extra = claims(NOW.getEpochSecond() + 60);
        extra.put("email", "a@b.example");
        assertThat(check(sign(PAIR, header(), extra), PAIR)).isEqualTo(new Rejected(Reason.CLAIMS));

        for (String claim : List.of("sub", "role", "exp")) {
            Map<String, Object> missing = claims(NOW.getEpochSecond() + 60);
            missing.remove(claim);
            assertThat(check(sign(PAIR, header(), missing), PAIR)).as(claim).isEqualTo(new Rejected(Reason.CLAIMS));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"user-1", "", "01a2b8111111711181111111111111111", "01a2b811-1111-7111-8111-11111111111g",
            "{01a2b811-1111-7111-8111-111111111111}"})
    void aSubThatIsNotAUuidIsRefused(String sub) {
        Map<String, Object> claims = claims(NOW.getEpochSecond() + 60);
        claims.put("sub", sub);

        assertThat(check(sign(PAIR, header(), claims), PAIR)).isEqualTo(new Rejected(Reason.CLAIMS));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ADMIN", "customer", "", "SUPER_ADMIN "})
    void anUnknownRoleIsRefused(String role) {
        Map<String, Object> claims = claims(NOW.getEpochSecond() + 60);
        claims.put("role", role);

        assertThat(check(sign(PAIR, header(), claims), PAIR)).isEqualTo(new Rejected(Reason.CLAIMS));
    }

    @Test
    void claimsOfTheWrongTypeAreRefused() {
        Map<String, Object> claims = claims(NOW.getEpochSecond() + 60);
        claims.put("exp", String.valueOf(NOW.getEpochSecond() + 60));
        assertThat(check(sign(PAIR, header(), claims), PAIR)).isEqualTo(new Rejected(Reason.CLAIMS));

        claims.put("exp", NOW.getEpochSecond() + 60.5);
        assertThat(check(sign(PAIR, header(), claims), PAIR)).isEqualTo(new Rejected(Reason.CLAIMS));

        claims = claims(NOW.getEpochSecond() + 60);
        claims.put("role", List.of("CUSTOMER"));
        assertThat(check(sign(PAIR, header(), claims), PAIR)).isEqualTo(new Rejected(Reason.CLAIMS));
    }

    @Test
    void aTokenExpiredTenSecondsAgoIsExpired() {   // AC-3
        assertThat(check(sign(PAIR, header(), claims(NOW.getEpochSecond() - 10)), PAIR))
                .isEqualTo(new Rejected(Reason.EXPIRED));
    }

    @Test
    void theClockSkewIsFiveSeconds() {
        assertThat(check(sign(PAIR, header(), claims(NOW.getEpochSecond() - 4)), PAIR)).isInstanceOf(Accepted.class);
        assertThat(check(sign(PAIR, header(), claims(NOW.getEpochSecond() - 5)), PAIR))
                .isEqualTo(new Rejected(Reason.EXPIRED));
    }

    @Test
    void expMayBeAtMostFifteenMinutesAhead() {   // AC-4: exp 2 h ahead
        assertThat(check(sign(PAIR, header(), claims(NOW.getEpochSecond() + 900)), PAIR)).isInstanceOf(Accepted.class);
        assertThat(check(sign(PAIR, header(), claims(NOW.getEpochSecond() + 901)), PAIR))
                .isEqualTo(new Rejected(Reason.CLAIMS));
        assertThat(check(sign(PAIR, header(), claims(NOW.getEpochSecond() + 7200)), PAIR))
                .isEqualTo(new Rejected(Reason.CLAIMS));
    }

    @Test
    void onlyTwoReasonsAnswerWithoutInvalidToken() {   // missing or malformed: WWW-Authenticate: Bearer alone
        assertThat(java.util.Arrays.stream(Reason.values()).filter(r -> !r.invalidToken()))
                .containsExactly(Reason.MISSING, Reason.MALFORMED);
        assertThat(Reason.TOO_LONG.tag()).isEqualTo("too_long");
    }

    @Test
    void settingsOutOfRangeAreRefused() {
        assertThatThrownBy(() -> new JwtProperties.Jwt(-1, 900)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JwtProperties.Jwt(5, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JwtProperties.Jwks(0, 30)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JwtProperties.Jwks(300, -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JwtProperties(null, new JwtProperties.Jwks(300, 30)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private TokenChecker.Result check(String token, KeyPair key) {
        TokenChecker.Read read = checker.read(List.of("Bearer " + token));
        if (read instanceof Rejected rejected) {
            return rejected;
        }
        return checker.verify((Unverified) read, new RSAKey.Builder((RSAPublicKey) key.getPublic()).keyID(KID).build());
    }

    /** Account's header (ACC-01 TokenIssuer): alg RS256, kid, typ JWT. */
    static Map<String, Object> header() {
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("alg", "RS256");
        header.put("kid", KID);
        header.put("typ", JOSEObjectType.JWT.getType());
        return header;
    }

    static Map<String, Object> claims(long exp) {
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("sub", USER.toString());
        claims.put("role", "CUSTOMER");
        claims.put("exp", exp);
        return claims;
    }

    static String sign(KeyPair pair, Map<String, Object> header, Map<String, Object> claims) {
        String signingInput = b64(header) + "." + b64(claims);
        try {
            java.security.Signature rsa = java.security.Signature.getInstance("SHA256withRSA");
            rsa.initSign(pair.getPrivate());
            rsa.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            return signingInput + "." + Base64URL.encode(rsa.sign());
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static String b64(Map<String, ?> json) {
        return Base64URL.encode(com.nimbusds.jose.util.JSONObjectUtils.toJSONString(json)).toString();
    }

    static KeyPair pair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
