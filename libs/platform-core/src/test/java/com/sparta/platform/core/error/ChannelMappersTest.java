package com.sparta.platform.core.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

/** CON-03: Retry-After for REST, and the GraphQL and WebSocket mappers (the channel test is ErrorChannelsTest). */
class ChannelMappersTest {

    private static final String REQUEST_ID = "0190f5c2-1d2e-7a3b-8c4d-5e6f7a8b9c0d";
    private static final SimpleMeterRegistry REGISTRY = new SimpleMeterRegistry();
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @BeforeAll
    static void addRegistry() {
        Metrics.addRegistry(REGISTRY);
    }

    @AfterAll
    static void removeRegistry() {
        Metrics.removeRegistry(REGISTRY);
    }

    @Test
    void retryAfterIsTheWholeSecondsRoundedUp() {
        assertThat(RestErrorMapper.retryAfter(Map.of("retryAfterSec", 30))).contains("30");
        assertThat(RestErrorMapper.retryAfter(Map.of("retryAfterSec", 30L))).contains("30");
        assertThat(RestErrorMapper.retryAfter(Map.of("retryAfterSec", 0))).contains("0");
        assertThat(RestErrorMapper.retryAfter(Map.of("retryAfterSec", 2.1))).contains("3");
    }

    @Test
    void noRetryAfterWithoutAUsableNumber() {
        Map<String, Object> nullValue = new HashMap<>();
        nullValue.put("retryAfterSec", null);

        assertThat(RestErrorMapper.retryAfter(null)).isEmpty();
        assertThat(RestErrorMapper.retryAfter(Map.of())).isEmpty();
        assertThat(RestErrorMapper.retryAfter(nullValue)).isEmpty();
        assertThat(RestErrorMapper.retryAfter(Map.of("triesLeft", 2))).isEmpty();
        assertThat(RestErrorMapper.retryAfter(Map.of("retryAfterSec", "30"))).isEmpty();
        assertThat(RestErrorMapper.retryAfter(Map.of("retryAfterSec", -1))).isEmpty();
        assertThat(RestErrorMapper.retryAfter(Map.of("retryAfterSec", Double.NaN))).isEmpty();
        assertThat(RestErrorMapper.retryAfter(Map.of("retryAfterSec", Double.POSITIVE_INFINITY))).isEmpty();
    }

    @Test
    void aGraphqlErrorHasCodeFieldDetailsAndRequestIdInExtensions() {
        var error = GraphqlErrorMapper.toError(new SpartaException(ErrorCode.USERNAME_TAKEN, "username",
                Map.of("retryAfterSec", 30)), List.of("signUp"), REQUEST_ID);

        assertThat(error.message()).isEqualTo(ErrorCode.USERNAME_TAKEN.message());
        assertThat(error.path()).containsExactly("signUp");
        assertThat(error.extensions()).containsExactly(Map.entry("code", "USERNAME_TAKEN"),
                Map.entry("field", "username"), Map.entry("details", Map.of("retryAfterSec", 30)),
                Map.entry("requestId", REQUEST_ID));
        assertThat(counted(ErrorCode.USERNAME_TAKEN, "graphql")).isEqualTo(1);
    }

    @Test
    void aGraphqlErrorWithoutFieldOrDetailsStillHasANullField() {
        var error = GraphqlErrorMapper.toError(new SpartaException(ErrorCode.NOT_FOUND), null, REQUEST_ID);

        assertThat(error.path()).isEmpty();
        assertThat(error.extensions()).containsEntry("field", null).doesNotContainKey("details");
        assertThat(JSON.writeValueAsString(error)).doesNotContain("\"path\"").contains("\"field\":null");
    }

    @Test
    void theWebSocketFrameAnswersItsRequest() {
        UUID ref = UUID.fromString("0190f5c2-1d2e-7a3b-8c4d-000000000001");

        var frame = WebSocketErrorMapper.toFrame(new SpartaException(ErrorCode.READ_ONLY, "text", Map.of()), ref,
                REQUEST_ID);

        assertThat(frame.type()).isEqualTo("error");
        assertThat(frame.id()).isNotNull().isNotEqualTo(ref);
        assertThat(frame.ref()).isEqualTo(ref);
        assertThat(frame.payload()).isEqualTo(new WebSocketErrorMapper.ErrorFrame.Payload("READ_ONLY",
                ErrorCode.READ_ONLY.message(), "text", REQUEST_ID, null));
        assertThat(JSON.writeValueAsString(frame)).doesNotContain("\"details\"");
        assertThat(counted(ErrorCode.READ_ONLY, "websocket")).isEqualTo(1);
    }

    @Test
    void aFrameAnsweringNoMessageHasNoRef() {
        var frame = WebSocketErrorMapper.toFrame(new SpartaException(ErrorCode.AUTH_REQUIRED), null, REQUEST_ID);

        assertThat(JSON.writeValueAsString(frame)).doesNotContain("\"ref\"").contains("\"field\":null");
    }

    private static double counted(ErrorCode code, String channel) {
        var counter = REGISTRY.find("sparta.errors").tag("code", code.name()).tag("channel", channel).counter();
        return counter == null ? 0 : counter.count();
    }
}
