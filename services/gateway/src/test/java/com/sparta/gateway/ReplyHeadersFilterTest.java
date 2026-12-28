package com.sparta.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

/** The reply headers of PLT-16 (GW-01 AC-8). */
class ReplyHeadersFilterTest {

    static HttpHeaders set(String routeId, boolean success) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Server", "jetty");
        headers.set("Cache-Control", "max-age=999");
        ReplyHeadersFilter.set(headers, routeId, success);
        return headers;
    }

    @Test
    void everyReplyGetsTheSecurityHeadersAndNoServer() {
        HttpHeaders headers = set("account.login", true);

        assertThat(headers.getFirst("Strict-Transport-Security")).isEqualTo("max-age=31536000; includeSubDomains");
        assertThat(headers.getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(headers.getFirst("Referrer-Policy")).isEqualTo("no-referrer");
        assertThat(headers.getFirst("Content-Security-Policy")).isEqualTo("default-src 'none'; frame-ancestors 'none'");
        assertThat(headers.get("Cache-Control")).containsExactly("no-store");
        assertThat(headers.containsHeader("Server")).isFalse();
    }

    @Test
    void onlyASuccessfulJwksReplyMayBeCached() {
        assertThat(set("account.getJwks", true).getFirst("Cache-Control")).isEqualTo("public, max-age=300");
        assertThat(set("account.getJwks", false).getFirst("Cache-Control")).isEqualTo("no-store");
        assertThat(set(null, true).getFirst("Cache-Control")).isEqualTo("no-store");
    }

    @Test
    void anEventStreamIsNotBufferedByIngressNginxNorCached() {   // GW-04
        for (String type : new String[] {"text/event-stream", "text/event-stream;charset=UTF-8"}) {
            HttpHeaders headers = new HttpHeaders();
            headers.set("Content-Type", type);
            ReplyHeadersFilter.set(headers, "notification.stream", true);

            assertThat(headers.getFirst("X-Accel-Buffering")).isEqualTo("no");
            assertThat(headers.getFirst("Cache-Control")).isEqualTo("no-store");
        }
    }

    @Test
    void otherRepliesKeepTheirBuffering() {
        assertThat(set("account.login", true).containsHeader("X-Accel-Buffering")).isFalse();
        HttpHeaders broken = new HttpHeaders();
        broken.set("Content-Type", "not a type");
        ReplyHeadersFilter.set(broken, "notification.stream", true);
        assertThat(broken.containsHeader("X-Accel-Buffering")).isFalse();
    }
}
