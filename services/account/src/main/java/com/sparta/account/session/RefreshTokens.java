package com.sparta.account.session;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

/**
 * Refresh tokens (§8.5, ACC-02): opaque, 256 random bits from SecureRandom, base64url without padding, so 43
 * characters. Account Redis keeps only {@link #hash}, the lower-case hex of SHA-256, and finds a session by it. 256
 * random bits need no salt or slow hash: nobody can guess one. Neither a token nor its hash is ever logged.
 */
@Component
public class RefreshTokens {

    /** 32 bytes = 256 bits. */
    static final int BYTES = 32;
    /** base64url of 32 bytes without padding. */
    static final int LENGTH = 43;
    private static final Pattern WELL_FORMED = Pattern.compile("[A-Za-z0-9_-]{" + LENGTH + "}");

    private final SecureRandom random = new SecureRandom();

    public String newToken() {
        byte[] bytes = new byte[BYTES];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** The request's check (input_validation): 43 base64url characters, else 400 FIELD_INVALID. */
    public static boolean isWellFormed(String token) {
        return token != null && WELL_FORMED.matcher(token).matches();
    }

    /** The stored form: lower-case hex of SHA-256 of the token's characters. */
    public static String hash(String token) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is part of every Java", e);
        }
    }
}
