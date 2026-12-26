package com.sparta.platform.conventions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class IdempotencyRecordTest {

    static final String HASH = "0123456789abcdef".repeat(4);

    @Test
    void aValidRecord() {
        UUID key = UUID.randomUUID();
        var record = new IdempotencyRecord("video.startUpload", "ip:abc", key, HASH);

        assertThat(record.key()).isEqualTo(key);
    }

    @Test
    void toStringNeverShowsTheKeyOrTheOwner() {
        UUID key = UUID.randomUUID();
        String text = new IdempotencyRecord("video.startUpload", "user-42", key, HASH).toString();

        assertThat(text).contains("video.startUpload").doesNotContain(key.toString()).doesNotContain("user-42");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" "})
    void aScopeIsRequired(String scope) {
        assertThatThrownBy(() -> new IdempotencyRecord(scope, "u", UUID.randomUUID(), HASH))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void scopeAndOwnerFitTheirColumns() {
        assertThatThrownBy(() -> new IdempotencyRecord("s".repeat(81), "u", UUID.randomUUID(), HASH))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new IdempotencyRecord("s", "u".repeat(65), UUID.randomUUID(), HASH))
                .isInstanceOf(IllegalArgumentException.class);
        new IdempotencyRecord("s".repeat(80), "u".repeat(64), UUID.randomUUID(), HASH);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" "})
    void anOwnerIsRequired(String owner) {
        assertThatThrownBy(() -> new IdempotencyRecord("s", owner, UUID.randomUUID(), HASH))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aKeyIsRequired() {
        assertThatThrownBy(() -> new IdempotencyRecord("s", "u", null, HASH)).isInstanceOf(NullPointerException.class);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"abc", "0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF",
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdeg"})
    void theHashIsSha256InLowercaseHex(String hash) {
        assertThatThrownBy(() -> new IdempotencyRecord("s", "u", UUID.randomUUID(), hash))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
