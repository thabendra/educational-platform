package com.sparta.account.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Base64;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

/** Refresh tokens: 256 random bits as 43 base64url characters, stored only as SHA-256 hex (§8.5, ACC-02). */
class RefreshTokensTest {

    final RefreshTokens tokens = new RefreshTokens();

    @Test
    void aTokenIs256RandomBitsIn43Base64urlCharacters() {
        String token = tokens.newToken();

        assertThat(token).hasSize(43).matches("[A-Za-z0-9_-]+");
        assertThat(Base64.getUrlDecoder().decode(token)).hasSize(32);
        assertThat(RefreshTokens.isWellFormed(token)).isTrue();
    }

    @Test
    void tokensDoNotRepeat() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 10_000; i++) {
            seen.add(tokens.newToken());
        }
        assertThat(seen).hasSize(10_000);
    }

    @Test
    void theHashIsSha256HexAndTheSameForTheSameToken() {
        // compared with a SHA-256 computed in the test itself
        String token = "A".repeat(43);

        assertThat(RefreshTokens.hash(token)).hasSize(64).matches("[0-9a-f]+")
                .isEqualTo(RefreshTokens.hash(token))
                .isEqualTo(sha256Hex(token))
                .isNotEqualTo(RefreshTokens.hash("A".repeat(42) + "B"));
        assertThat(RefreshTokens.hash(token)).doesNotContain(token);
    }

    @Test
    void onlyA43CharacterBase64urlTokenIsWellFormed() {
        assertThat(RefreshTokens.isWellFormed(null)).isFalse();
        assertThat(RefreshTokens.isWellFormed("")).isFalse();
        assertThat(RefreshTokens.isWellFormed("A".repeat(42))).isFalse();
        assertThat(RefreshTokens.isWellFormed("A".repeat(44))).isFalse();
        assertThat(RefreshTokens.isWellFormed("A".repeat(42) + "=")).as("no padding").isFalse();
        assertThat(RefreshTokens.isWellFormed("A".repeat(42) + "+")).as("base64url, not base64").isFalse();
        assertThat(RefreshTokens.isWellFormed("A".repeat(42) + "/")).isFalse();
        assertThat(RefreshTokens.isWellFormed("A".repeat(42) + "\n")).isFalse();
        assertThat(RefreshTokens.isWellFormed("a-_9".repeat(10) + "abc")).isTrue();
    }

    static String sha256Hex(String s) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
