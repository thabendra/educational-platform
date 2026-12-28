package com.sparta.account.signup;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.UUID;

import org.springframework.stereotype.Component;

/**
 * The emailed code (FR-SU-06): {@code account.code.length} random digits from SecureRandom, leading zeros kept.
 * Redis keeps only {@link #hash}: SHA-256 of "signupId:code", so the same code of two sign-ups gives two hashes.
 * A 6-digit code has only a million values, so the hash alone would not stop someone who can read Redis; the
 * code's 10 minutes and ACC-04's 5 tries do. The code is never logged.
 */
@Component
public class SignupCodes {

    private final SecureRandom random = new SecureRandom();
    private final int length;

    public SignupCodes(AccountSignupProperties settings) {
        this.length = settings.code().length();
    }

    public String newCode() {
        StringBuilder code = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            code.append((char) ('0' + random.nextInt(10)));
        }
        return code.toString();
    }

    /** The stored form: lower-case hex of SHA-256("signupId:code"). ACC-04 compares a typed code with it. */
    public static String hash(UUID signupId, String code) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((signupId + ":" + code).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is part of every Java", e);
        }
    }
}
