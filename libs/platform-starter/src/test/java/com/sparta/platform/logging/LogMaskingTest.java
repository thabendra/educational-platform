package com.sparta.platform.logging;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Locale;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class LogMaskingTest {

    static Stream<String> keys() {
        return LogMasking.KEYS.stream();
    }

    @ParameterizedTest
    @MethodSource("keys")
    void masksEveryLayerOneKeyInAnyCase(String key) {
        assertThat(LogMasking.mask(key, "value")).isEqualTo("***");
        assertThat(LogMasking.mask(key.toUpperCase(Locale.ROOT), "value")).isEqualTo("***");
        assertThat(LogMasking.mask(key.toLowerCase(Locale.ROOT), "value")).isEqualTo("***");
    }

    @ParameterizedTest
    @ValueSource(strings = {"userId", "errorCode", "emailDomain", "event", "videoId", "passwordLength", "tokens"})
    void leavesOtherFieldsAlone(String key) {
        assertThat(LogMasking.mask(key, "value")).isEqualTo("value");
    }

    @Test
    void hasExactlyTheKeysOfTheSpec() {
        assertThat(LogMasking.KEYS).containsExactlyInAnyOrder(
                "password", "passwordConfirm", "currentPassword", "newPassword", "newPasswordConfirm",
                "otp", "verificationCode", "resetCode", "inviteCode", "token", "accessToken", "refreshToken",
                "resetToken", "uploadToken", "authorization", "cookie", "x-upload-token", "email",
                "firstName", "lastName", "body", "text");
        assertThat(LogMasking.isMasked(null)).isFalse();
    }
}
