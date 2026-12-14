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

    private final SpartaJsonLogFormatter formatter =
            new SpartaJsonLogFormatter(new MockEnvironment().withProperty("spring.application.name", "hello"));

    @Test
    void writesOneJsonObjectPerLineWithTheSharedFields() {
        Logger logger = new LoggerContext().getLogger("com.sparta.Test");
        var event = new LoggingEvent("x", logger, Level.ERROR, "request.failed",
                new IllegalStateException("boom"), null);
        event.setMDCPropertyMap(Map.of("requestId", "0190f5c2-1d2e-7a3b-8c4d-5e6f7a8b9c0d", "trace_id", "abc123"));
        event.addKeyValuePair(new KeyValuePair("event", "request.failed"));
        event.addKeyValuePair(new KeyValuePair("startupMs", 1234L));

        String line = formatter.format(event);

        assertThat(line).endsWith("\n").doesNotContain("\n{");
        assertThat(line.strip()).doesNotContain("\n\"");
        JsonNode json = JsonMapper.builder().build().readTree(line);
        assertThat(json.path("level").asString()).isEqualTo("ERROR");
        assertThat(json.path("service").asString()).isEqualTo("hello");
        assertThat(json.path("requestId").asString()).isEqualTo("0190f5c2-1d2e-7a3b-8c4d-5e6f7a8b9c0d");
        assertThat(json.path("traceId").asString()).isEqualTo("abc123");
        assertThat(json.path("message").asString()).isEqualTo("request.failed");
        assertThat(json.path("event").asString()).isEqualTo("request.failed");
        assertThat(json.path("startupMs").asLong()).isEqualTo(1234L);
        assertThat(json.path("time").asString()).endsWith("Z");
        assertThat(json.path("stackTrace").asString()).contains("IllegalStateException: boom");
    }
}
