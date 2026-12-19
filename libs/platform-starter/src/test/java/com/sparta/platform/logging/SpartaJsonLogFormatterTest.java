package com.sparta.platform.logging;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;

import org.junit.jupiter.api.Test;
import org.slf4j.event.KeyValuePair;
import org.springframework.mock.env.MockEnvironment;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class SpartaJsonLogFormatterTest {

    private static final String REQUEST_ID = "0190f5c2-1d2e-7a3b-8c4d-5e6f7a8b9c0d";

    private final SpartaJsonLogFormatter formatter =
            new SpartaJsonLogFormatter(new MockEnvironment().withProperty("spring.application.name", "hello"));

    @Test
    void writesOneJsonObjectPerLineWithTheSharedFields() {
        var event = event(Level.ERROR, "request.failed", new IllegalStateException("boom"),
                Map.of("request_id", REQUEST_ID, "trace_id", "abc123", "span_id", "def456", "user_id", "0190f5c2-0000-7000-8000-000000000001", "event_id", "0190f5c2-0000-7000-8000-000000000002"));
        event.addKeyValuePair(new KeyValuePair("event", "request.failed"));
        event.addKeyValuePair(new KeyValuePair("startupMs", 1234L));

        String line = formatter.format(event);

        assertThat(line).endsWith("\n").doesNotContain("\n{");
        assertThat(line.strip()).doesNotContain("\n\"");
        JsonNode json = read(line);
        assertThat(json.path("@timestamp").asString()).endsWith("Z");
        assertThat(json.path("level").asString()).isEqualTo("ERROR");
        assertThat(json.path("service").asString()).isEqualTo("hello");
        assertThat(json.path("logger").asString()).isEqualTo("com.sparta.Test");
        assertThat(json.path("message").asString()).isEqualTo("request.failed");
        assertThat(json.path("request_id").asString()).isEqualTo(REQUEST_ID);
        assertThat(json.path("trace_id").asString()).isEqualTo("abc123");
        assertThat(json.path("span_id").asString()).isEqualTo("def456");
        assertThat(json.path("user_id").asString()).endsWith("0001");
        assertThat(json.path("event_id").asString()).endsWith("0002");
        assertThat(json.path("event").asString()).isEqualTo("request.failed");
        assertThat(json.path("startupMs").asLong()).isEqualTo(1234L);
        assertThat(json.path("error.stack").asString()).contains("IllegalStateException: boom");
    }

    @Test
    void leavesOutContextFieldsThatAreNotSet() {
        JsonNode json = read(formatter.format(event(Level.INFO, "service.started", null)));
        assertThat(json.has("request_id")).isFalse();
        assertThat(json.has("user_id")).isFalse();
        assertThat(json.has("error.stack")).isFalse();
    }

    @Test
    void masksSecretFieldsAndKeepsErrorCodes() {   // AC-2 and AC-11, stdout side
        var event = event(Level.INFO, "request.rejected", null);
        event.addKeyValuePair(new KeyValuePair("password", "Secret123"));
        event.addKeyValuePair(new KeyValuePair("AccessToken", "eyJ.a.b"));
        event.addKeyValuePair(new KeyValuePair("email", "a@b.org"));
        event.addKeyValuePair(new KeyValuePair("emailDomain", "b.org"));
        event.addKeyValuePair(new KeyValuePair("errorCode", "USERNAME_TAKEN"));

        String line = formatter.format(event);

        assertThat(line).doesNotContain("Secret123", "eyJ.a.b", "a@b.org");
        JsonNode json = read(line);
        assertThat(json.path("password").asString()).isEqualTo("***");
        assertThat(json.path("AccessToken").asString()).isEqualTo("***");
        assertThat(json.path("email").asString()).isEqualTo("***");
        assertThat(json.path("emailDomain").asString()).isEqualTo("b.org");
        assertThat(json.path("errorCode").asString()).isEqualTo("USERNAME_TAKEN");
    }

    @Test
    void aKeyValuePairCannotOverwriteASharedField() {
        var event = event(Level.INFO, "x", null, Map.of("request_id", REQUEST_ID));
        event.addKeyValuePair(new KeyValuePair("request_id", "forged"));
        event.addKeyValuePair(new KeyValuePair("level", "DEBUG"));

        JsonNode json = read(formatter.format(event));
        assertThat(json.path("request_id").asString()).isEqualTo(REQUEST_ID);
        assertThat(json.path("level").asString()).isEqualTo("INFO");
    }

    private static LoggingEvent event(Level level, String message, Throwable error) {
        return event(level, message, error, Map.of());
    }

    private static LoggingEvent event(Level level, String message, Throwable error, Map<String, String> mdc) {
        Logger logger = new LoggerContext().getLogger("com.sparta.Test");
        var event = new LoggingEvent("x", logger, level, message, error, null);
        event.setMDCPropertyMap(mdc);
        return event;
    }

    private static JsonNode read(String line) {
        return JsonMapper.builder().build().readTree(line);
    }
}
