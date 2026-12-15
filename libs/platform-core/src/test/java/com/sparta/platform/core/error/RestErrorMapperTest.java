package com.sparta.platform.core.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;

import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** RestErrorMapper for every catalogue code (one case per code), plus AC-7. */
class RestErrorMapperTest {

    private static final String REQUEST_ID = "0190f5c2-1d2e-7a3b-8c4d-5e6f7a8b9c0d";
    private static final SimpleMeterRegistry REGISTRY = new SimpleMeterRegistry();

    @BeforeAll
    static void addRegistry() {
        Metrics.addRegistry(REGISTRY);
    }

    @AfterAll
    static void removeRegistry() {
        Metrics.removeRegistry(REGISTRY);
    }

    @ParameterizedTest
    @EnumSource(ErrorCode.class)
    void everyCodeMapsToItsCatalogueMessageAndCountsOnce(ErrorCode code) {
        double before = count(code);

        ErrorReply reply = RestErrorMapper.toReply(new SpartaException(code, "field1", Map.of("retryAfterSec", 7)),
                REQUEST_ID);

        assertThat(reply.error().code()).isEqualTo(code.name());
        assertThat(reply.error().message()).isEqualTo(code.message().replace("{retryAfterSec}", "7"))
                .doesNotContain("{");
        assertThat(reply.error().field()).isEqualTo("field1");
        assertThat(reply.error().requestId()).isEqualTo(REQUEST_ID);
        assertThat(reply.error().details()).containsEntry("retryAfterSec", 7);
        assertThat(count(code)).isEqualTo(before + 1);
    }

    @Test
    void resendTooSoonFillsTheNumber() {                                                         // AC-7
        ErrorReply reply = RestErrorMapper.toReply(
                new SpartaException(ErrorCode.RESEND_TOO_SOON, null, Map.of("retryAfterSec", 42)), REQUEST_ID);

        assertThat(ErrorCode.RESEND_TOO_SOON.httpStatus()).isEqualTo(429);
        assertThat(reply.error().code()).isEqualTo("RESEND_TOO_SOON");
        assertThat(reply.error().message()).isEqualTo("You can request a new code in 42 seconds.");
        assertThat(reply.error().details()).containsEntry("retryAfterSec", 42);
        assertThat(reply.error().field()).isNull();
    }

    @Test
    void noDetailsMeansNoDetailsObject() {
        assertThat(RestErrorMapper.toReply(new SpartaException(ErrorCode.NOT_FOUND), REQUEST_ID).error().details())
                .isNull();
        assertThat(RestErrorMapper.toReply(ErrorCode.NOT_FOUND, null, Map.of(), REQUEST_ID).error().details()).isNull();
    }

    @Test
    void theReplyHasNoTextFromTheExceptionOrItsCause() {
        var e = new SpartaException(ErrorCode.INTERNAL_ERROR, null, null,
                new IllegalStateException("select * from users where secret"));
        ErrorReply reply = RestErrorMapper.toReply(e, REQUEST_ID);
        assertThat(reply.toString()).doesNotContain("select").doesNotContain("IllegalStateException");
    }

    @Test
    void theReplyDoesNotChangeWhenTheCallersMapChanges() {
        Map<String, Object> details = new HashMap<>(Map.of("triesLeft", 2));
        ErrorReply reply = RestErrorMapper.toReply(ErrorCode.CODE_INVALID, null, details, REQUEST_ID);
        details.put("triesLeft", 1);
        assertThat(reply.error().details()).containsEntry("triesLeft", 2);
    }

    private static double count(ErrorCode code) {
        var counter = REGISTRY.find("sparta.errors").tag("code", code.name()).tag("channel", "rest").counter();
        return counter == null ? 0 : counter.count();
    }
}
