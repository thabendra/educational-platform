package com.sparta.platform.logging;

import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Layer 1 of log masking (PLT-08, NFR-SE-10, NFR-PR-07): a log field whose name is one of the known
 * secret or personal keys (any case) is written as {@value #MASKED}. This is the safety net; services
 * still never put such values in a log field on purpose (email may be logged as emailDomain only).
 *
 * The same keys are masked again in the collector for the records the agent sends over OTLP
 * (deploy/helm/otel-collector); a unit test keeps both lists the same.
 */
public final class LogMasking {

    public static final String MASKED = "***";

    /** The layer-1 keys of PLT-08, as the spec writes them. */
    public static final Set<String> KEYS = Set.of(
            "password", "passwordConfirm", "currentPassword", "newPassword", "newPasswordConfirm",
            "otp", "verificationCode", "resetCode", "inviteCode",
            "token", "accessToken", "refreshToken", "resetToken", "uploadToken",
            "authorization", "cookie", "x-upload-token",
            "email", "firstName", "lastName", "body", "text");

    private static final Set<String> LOWER_KEYS =
            KEYS.stream().map(k -> k.toLowerCase(Locale.ROOT)).collect(Collectors.toUnmodifiableSet());

    private LogMasking() {
    }

    /** True when a field with this name must never show its value. */
    public static boolean isMasked(String key) {
        return key != null && LOWER_KEYS.contains(key.toLowerCase(Locale.ROOT));
    }

    /** {@value #MASKED} for a masked key, otherwise the value unchanged. */
    public static Object mask(String key, Object value) {
        return isMasked(key) ? MASKED : value;
    }
}
