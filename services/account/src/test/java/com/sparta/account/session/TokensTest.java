package com.sparta.account.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;

import com.sparta.account.jwt.IssuedToken;

import org.junit.jupiter.api.Test;

/** Credentials never show in a log line or an exception message (never_log: refresh tokens). */
class TokensTest {

    @Test
    void neitherTokenShowsInToString() {
        String refresh = new RefreshTokens().newToken();
        Tokens tokens = new Tokens(new IssuedToken("header.payload.signature", 60), refresh, 1800);

        assertThat(tokens.toString()).doesNotContain(refresh).doesNotContain("header.payload.signature")
                .contains("refreshTokenExpiresInSec=1800").contains("expiresInSec=60");
    }

    @Test
    void theRotationResultsNeedTheirIds() {
        assertThatThrownBy(() -> new Tokens(null, "x", 1)).hasMessageContaining("access");
        assertThatThrownBy(() -> new Rotation.Reused(null)).hasMessageContaining("userId");
        assertThatThrownBy(() -> new Rotation.Rotated(UUID.randomUUID(), UUID.randomUUID(), false, null, 1, false))
                .hasMessageContaining("createdAt");
        assertThat(new Rotation.Rotated(UUID.randomUUID(), UUID.randomUUID(), true, Instant.EPOCH, 5, true).repeated())
                .isTrue();
    }
}
