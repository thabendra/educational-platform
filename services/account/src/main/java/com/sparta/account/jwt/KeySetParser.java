package com.sparta.account.jwt;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.text.ParseException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.util.JSONObjectUtils;

import com.sparta.account.jwt.SigningKey.State;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads the signing key set from the secret's JSON and checks it (ACC-01, §8.5; "the key set is validated on every
 * load"). The JSON is {@code [{kid, state, privateKeyPem, publicJwk, createdAt}]}:
 * <ul>
 *   <li>kid: a UUIDv7, different for every key; state: NEXT, CURRENT or PREVIOUS, at most one key each, exactly one
 *       CURRENT; createdAt: an ISO-8601 instant;</li>
 *   <li>publicJwk: exactly kty RSA, n, e, kid (the entry's), alg RS256 and use sig, of a 2048-bit key;</li>
 *   <li>privateKeyPem: PKCS#8 ({@code BEGIN PRIVATE KEY}) of the same key pair; CURRENT and NEXT must have one,
 *       PREVIOUS keeps it only from rotation step 2 to step 3.</li>
 * </ul>
 * A set that breaks a rule is refused with {@link InvalidKeySetException}, whose reason names the rule and the kid and
 * never holds key material, so it can go into the keys.invalid log line.
 */
public final class KeySetParser {

    static final int KEY_BITS = 2048;
    private static final Set<String> PUBLIC_FIELDS = Set.of("kty", "n", "e", "kid", "alg", "use");
    private static final String BEGIN = "-----BEGIN PRIVATE KEY-----";
    private static final String END = "-----END PRIVATE KEY-----";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private KeySetParser() {
    }

    /** The key set in {@code json}, or {@link InvalidKeySetException} naming the first rule it breaks. */
    public static KeySet parse(String json) {
        JsonNode root;
        try {
            root = JSON.readTree(json == null ? "" : json);
        } catch (JacksonException e) {
            throw new InvalidKeySetException("the key set is not JSON");   // no cause: its message may quote the text
        }
        if (root == null || !root.isArray() || root.isEmpty()) {
            throw new InvalidKeySetException("the key set is not a non-empty JSON array");
        }
        Map<State, SigningKey> byState = new EnumMap<>(State.class);
        Set<UUID> kids = new HashSet<>();
        int index = 0;
        for (JsonNode entry : root) {
            SigningKey key = key(entry, index++);
            if (!kids.add(key.kid())) {
                throw new InvalidKeySetException("kid " + key.kid() + " is used twice");
            }
            if (byState.putIfAbsent(key.state(), key) != null) {
                throw new InvalidKeySetException("two " + key.state() + " keys");
            }
        }
        if (!byState.containsKey(State.CURRENT)) {
            throw new InvalidKeySetException("no CURRENT key");
        }
        return new KeySet(byState.get(State.CURRENT), byState.get(State.NEXT), byState.get(State.PREVIOUS));
    }

    private static SigningKey key(JsonNode entry, int index) {
        String where = "entry " + index;
        if (!entry.isObject()) {
            throw new InvalidKeySetException(where + " is not an object");
        }
        UUID kid = kid(string(entry, "kid", where), where);
        where = "kid " + kid;
        State state;
        try {
            state = State.valueOf(string(entry, "state", where));
        } catch (IllegalArgumentException e) {
            throw new InvalidKeySetException(where + ": state is not NEXT, CURRENT or PREVIOUS");
        }
        Instant createdAt;
        try {
            createdAt = Instant.parse(string(entry, "createdAt", where));
        } catch (DateTimeParseException e) {
            throw new InvalidKeySetException(where + ": createdAt is not an ISO-8601 instant");
        }
        RSAKey publicJwk = publicJwk(entry.get("publicJwk"), kid, where);

        JsonNode pem = entry.get("privateKeyPem");
        RSAPrivateCrtKey privateKey = null;
        if (pem == null || pem.isNull()) {
            if (state != State.PREVIOUS) {
                throw new InvalidKeySetException(where + ": a " + state + " key needs its privateKeyPem");
            }
        } else {
            if (!pem.isString()) {
                throw new InvalidKeySetException(where + ": privateKeyPem is not a string");
            }
            privateKey = privateKey(pem.stringValue(), where);
            matches(privateKey, publicJwk, where);
        }
        return new SigningKey(kid, state, publicJwk, privateKey, createdAt);
    }

    private static String string(JsonNode entry, String field, String where) {
        JsonNode value = entry.get(field);
        if (value == null || !value.isString()) {
            throw new InvalidKeySetException(where + ": " + field + " is missing or not a string");
        }
        return value.stringValue();
    }

    private static UUID kid(String text, String where) {
        UUID kid;
        try {
            kid = UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            throw new InvalidKeySetException(where + ": kid is not a UUID");
        }
        if (!kid.toString().equals(text) || kid.version() != 7) {
            throw new InvalidKeySetException(where + ": kid is not a UUIDv7 in lower case");
        }
        return kid;
    }

    private static RSAKey publicJwk(JsonNode node, UUID kid, String where) {
        if (node == null || !node.isObject()) {
            throw new InvalidKeySetException(where + ": publicJwk is missing or not an object");
        }
        RSAKey jwk;
        try {
            Map<String, Object> fields = JSONObjectUtils.parse(JSON.writeValueAsString(node));
            if (!fields.keySet().equals(PUBLIC_FIELDS)) {   // also refuses private parts (d, p, q, ...)
                throw new InvalidKeySetException(where + ": publicJwk must have exactly kty, n, e, kid, alg and use");
            }
            jwk = RSAKey.parse(fields);
        } catch (ParseException | JacksonException e) {
            throw new InvalidKeySetException(where + ": publicJwk is not an RSA JWK");
        }
        if (!kid.toString().equals(jwk.getKeyID())) {
            throw new InvalidKeySetException(where + ": publicJwk has another kid");
        }
        if (!KeyUse.SIGNATURE.equals(jwk.getKeyUse()) || !JWSAlgorithm.RS256.equals(jwk.getAlgorithm())) {
            throw new InvalidKeySetException(where + ": publicJwk must be use sig, alg RS256");
        }
        if (jwk.size() != KEY_BITS) {
            throw new InvalidKeySetException(where + ": the key has " + jwk.size() + " bits, not " + KEY_BITS);
        }
        return jwk;
    }

    private static RSAPrivateCrtKey privateKey(String pem, String where) {
        String text = pem.strip();
        if (!text.startsWith(BEGIN) || !text.endsWith(END)) {
            throw new InvalidKeySetException(where + ": privateKeyPem is not PKCS#8 (BEGIN PRIVATE KEY)");
        }
        try {
            byte[] der = Base64.getMimeDecoder().decode(text.substring(BEGIN.length(), text.length() - END.length()));
            PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
            if (key instanceof RSAPrivateCrtKey rsa) {
                return rsa;
            }
        } catch (IllegalArgumentException | GeneralSecurityException e) {
            // falls through: the reason must not quote the key
        }
        throw new InvalidKeySetException(where + ": privateKeyPem is not an RSA private key");
    }

    private static void matches(RSAPrivateCrtKey privateKey, RSAKey publicJwk, String where) {
        RSAPublicKey publicKey;
        try {
            publicKey = publicJwk.toRSAPublicKey();
        } catch (JOSEException e) {
            throw new InvalidKeySetException(where + ": publicJwk is not an RSA public key");
        }
        if (!privateKey.getModulus().equals(publicKey.getModulus())
                || !privateKey.getPublicExponent().equals(publicKey.getPublicExponent())) {
            throw new InvalidKeySetException(where + ": privateKeyPem is not the private key of publicJwk");
        }
    }

    /** A key set that breaks a rule. The reason names the rule and the kid, never key material; it has no cause. */
    public static final class InvalidKeySetException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        public InvalidKeySetException(String reason) {
            super(reason);
        }
    }
}
