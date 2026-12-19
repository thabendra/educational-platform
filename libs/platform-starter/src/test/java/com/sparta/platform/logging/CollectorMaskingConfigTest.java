package com.sparta.platform.logging;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.sparta.platform.testing.CollectorConfig;

/**
 * Layer 2 of masking (PLT-08) as written in deploy/helm/otel-collector/values.yaml: the collector masks the same keys
 * as {@link LogMasking}, and its patterns catch JWTs, bearer tokens and email addresses but leave ids and codes alone.
 * The collector runs RE2 and Java runs java.util.regex; for these simple patterns both match the same text.
 */
class CollectorMaskingConfigTest {

    private static final CollectorConfig CONFIG = CollectorConfig.load();

    @Test
    void theCollectorMasksExactlyTheLayerOneKeys() {
        assertThat(CONFIG.maskedKeys()).containsExactlyInAnyOrderElementsOf(LogMasking.KEYS);
        // Each key is renamed to its spec name and then set to ***, in that order.
        List<String> statements = CONFIG.logStatements();
        for (String key : LogMasking.KEYS) {
            int rename = statements.indexOf(
                    "replace_all_patterns(log.attributes, \"key\", \"(?i)^" + key + "$\", \"" + key + "\")");
            int mask = statements.indexOf(
                    "set(log.attributes[\"" + key + "\"], \"***\") where log.attributes[\"" + key + "\"] != nil");
            assertThat(rename).as("rename of " + key).isNotNegative();
            assertThat(mask).as("mask of " + key).isGreaterThan(rename);
        }
    }

    @Test
    void hasTheThreePatternsOfTheSpec() {
        assertThat(CONFIG.redactionPatterns()).containsExactly(
                "eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+",
                "(?i)bearer\\s+\\S+",
                "[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "token eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.c2lnbmF0dXJl here",
            "Authorization: Bearer abc.def-123",
            "header bearer   xyz",
            "mail ann.lee+test@example.co.uk now",
            "a@b.io",
    })
    void redactsSecretsAndEmails(String text) {
        String redacted = redact(text);
        assertThat(redacted).contains("[REDACTED]");
        assertThat(redacted).doesNotContain("eyJhbGci", "abc.def", "xyz", "ann.lee", "a@b.io");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "request 0190f5c2-1d2e-7a3b-8c4d-5e6f7a8b9c0d done",
            "errorCode USERNAME_TAKEN",
            "emailDomain example.org",
            "GET /hello/pings/42 took 12 ms",
            "eyJ alone is not a token",
    })
    void leavesIdsCodesAndPlainTextAlone(String text) {
        assertThat(redact(text)).isEqualTo(text);
    }

    private static String redact(String text) {
        String result = text;
        for (String pattern : CONFIG.redactionPatterns()) {
            result = Pattern.compile(pattern).matcher(result).replaceAll("[REDACTED]");
        }
        return result;
    }
}
