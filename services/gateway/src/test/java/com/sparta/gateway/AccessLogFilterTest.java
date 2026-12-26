package com.sparta.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** The access log's clientIpHash is CON-04's ip hash: the first 32 hex characters of SHA-256. */
class AccessLogFilterTest {

    @Test
    void theIpHashIsSha256CutTo32HexCharacters() {
        assertThat(AccessLogFilter.hash("9.9.9.9")).isEqualTo(sha256("9.9.9.9").substring(0, 32))
                .matches("[0-9a-f]{32}");
        assertThat(AccessLogFilter.hash("9.9.9.9")).isNotEqualTo(AccessLogFilter.hash("9.9.9.8"));
    }

    static String sha256(String text) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
