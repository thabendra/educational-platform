package com.sparta.video;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Arrays;
import java.util.Base64;

/**
 * A stream signing key made for the tests (VID-10): no private key is kept in git (gitleaks, NFR-SE-09), so each test
 * run makes its own RSA pair and writes the secret's file as Terraform's secret holds it: {@code {"key-pair-id",
 * "private-key"}} with the key as PKCS#1 PEM.
 */
public final class TestStreamKey {

    public static final String KEY_PAIR_ID = "K2TESTKEYPAIR";
    public static final KeyPair PAIR = newPair();
    private static Path file;

    private TestStreamKey() {
    }

    public static KeyPair newPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The shared key's file, made once per test run. */
    public static synchronized Path file() {
        if (file == null) {
            file = write(Path.of(System.getProperty("java.io.tmpdir")), KEY_PAIR_ID, pkcs1Pem(PAIR));
        }
        return file;
    }

    /** A new key file in {@code folder}. */
    public static Path write(Path folder, String keyPairId, String pem) {
        try {
            Path written = Files.createTempFile(folder, "cloudfront-key", ".json");
            Files.writeString(written, json(keyPairId, pem), StandardCharsets.UTF_8);
            written.toFile().deleteOnExit();
            return written;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static String json(String keyPairId, String pem) {
        return "{\"key-pair-id\": \"" + keyPairId + "\", \"private-key\": \"" + pem.replace("\n", "\\n") + "\"}";
    }

    /** PKCS#1 (BEGIN RSA PRIVATE KEY), as Terraform's tls_private_key writes it. */
    public static String pkcs1Pem(KeyPair pair) {
        byte[] pkcs8 = pair.getPrivate().getEncoded();
        // PrivateKeyInfo: 30 82 LL LL | 02 01 00 | 30 0d <rsaEncryption, NULL> | 04 82 LL LL <RSAPrivateKey>
        if (pkcs8[22] != 0x04 || pkcs8[23] != (byte) 0x82) {
            throw new IllegalStateException("unexpected PKCS#8 layout");
        }
        return pem("RSA PRIVATE KEY", Arrays.copyOfRange(pkcs8, 26, pkcs8.length));
    }

    /** PKCS#8 (BEGIN PRIVATE KEY). */
    public static String pkcs8Pem(KeyPair pair) {
        return pem("PRIVATE KEY", pair.getPrivate().getEncoded());
    }

    private static String pem(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der)
                + "\n-----END " + type + "-----\n";
    }
}
