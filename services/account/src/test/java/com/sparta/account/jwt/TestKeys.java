package com.sparta.account.jwt;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.sparta.platform.core.id.Ids;

import tools.jackson.databind.json.JsonMapper;

/** Test key pairs made in the test (ACC-01 test_data) and the key set JSON the secret holds. */
public final class TestKeys {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static Path keySetFile;

    private TestKeys() {
    }

    /**
     * A file with a valid key set (one CURRENT key), for tests that start the whole service:
     * {@code registry.add("sparta.account.jwt.key-set-file", TestKeys::keySetFile)}.
     */
    public static synchronized String keySetFile() {
        if (keySetFile == null) {
            try {
                keySetFile = Files.createTempFile("account-jwt-keys", ".json");
                keySetFile.toFile().deleteOnExit();
                Files.writeString(keySetFile, json(entry("CURRENT", pair(2048), true)));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return keySetFile.toString();
    }

    static KeyPair pair(int bits) {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(bits);
            return generator.generateKeyPair();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String pem(KeyPair pair) {
        String body = Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(pair.getPrivate().getEncoded());
        return "-----BEGIN PRIVATE KEY-----\n" + body + "\n-----END PRIVATE KEY-----\n";
    }

    /** One entry of the key set: {kid, state, privateKeyPem, publicJwk, createdAt}. Change it freely in a test. */
    static Map<String, Object> entry(String state, KeyPair pair, boolean withPrivateKey) {
        UUID kid = Ids.newId();
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("kid", kid.toString());
        entry.put("state", state);
        if (withPrivateKey) {
            entry.put("privateKeyPem", pem(pair));
        }
        entry.put("publicJwk", new LinkedHashMap<>(jwk(pair, kid.toString()).toJSONObject()));
        entry.put("createdAt", Instant.parse("2026-12-01T10:00:00Z").toString());
        return entry;
    }

    static RSAKey jwk(KeyPair pair, String kid) {
        return new RSAKey.Builder((RSAPublicKey) pair.getPublic()).keyID(kid).keyUse(KeyUse.SIGNATURE)
                .algorithm(JWSAlgorithm.RS256).build();
    }

    @SafeVarargs
    static String json(Map<String, Object>... entries) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map<String, Object> entry : entries) {
            list.add(entry);
        }
        return JSON.writeValueAsString(list);
    }
}
