package com.sparta.platform.json;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import com.sparta.platform.TestApplication;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;

import tools.jackson.databind.exc.UnrecognizedPropertyException;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(classes = TestApplication.class, properties = "spring.grpc.server.port=0")
class JsonMappersTest {

    record Event(String id, int count) {
    }

    @Autowired
    @Qualifier(SpartaJsonConfiguration.LENIENT)
    JsonMapper lenientMapper;

    @Autowired
    @Qualifier(SpartaJsonConfiguration.REST_REQUEST)
    JsonMapper restRequestMapper;

    @Autowired
    JsonMapper defaultMapper;

    @Test
    void lenientMapperIgnoresUnknownFields() {
        // AC-13: an event with an extra field newField is read and newField is ignored.
        Event event = lenientMapper.readValue("{\"id\":\"e1\",\"count\":2,\"newField\":\"x\"}", Event.class);
        assertThat(event).isEqualTo(new Event("e1", 2));
    }

    @Test
    void restRequestMapperRefusesUnknownFields() {
        assertThatThrownBy(() -> restRequestMapper.readValue("{\"id\":\"e1\",\"count\":2,\"newField\":\"x\"}",
                Event.class))
                .isInstanceOf(UnrecognizedPropertyException.class)
                .hasMessageContaining("newField");
    }

    @Test
    void lenientMapperIsTheDefault() {
        assertThat(defaultMapper).isSameAs(lenientMapper);
    }

    // ── times (PLT-03 AC-12): UTC, exactly milliseconds, Z ─────────────────────

    record Stamped(Instant at) {
    }

    @Test
    void wholeSecondsGetThreeZeroDigits() {
        assertThat(lenientMapper.writeValueAsString(Instant.parse("2026-01-02T03:04:05Z")))
                .isEqualTo("\"2026-01-02T03:04:05.000Z\"");
    }

    @Test
    void microsecondsFromPostgresqlAreCutToMillisecondsNeverRoundedUp() {
        assertThat(lenientMapper.writeValueAsString(Instant.parse("2026-11-22T10:15:30.123999Z")))
                .isEqualTo("\"2026-11-22T10:15:30.123Z\"");
        assertThat(lenientMapper.writeValueAsString(Instant.parse("2026-12-31T23:59:59.999999999Z")))
                .isEqualTo("\"2026-12-31T23:59:59.999Z\"");
    }

    @Test
    void timesInsideObjectsAndBothMappersUseTheSameShape() {
        Stamped value = new Stamped(Instant.parse("2026-11-22T10:15:30.1Z"));
        assertThat(lenientMapper.writeValueAsString(value)).isEqualTo("{\"at\":\"2026-11-22T10:15:30.100Z\"}");
        assertThat(restRequestMapper.writeValueAsString(value)).isEqualTo("{\"at\":\"2026-11-22T10:15:30.100Z\"}");
    }

    @Test
    void anyIsoTimeIsReadAndComesBackAsTheSameMoment() {
        assertThat(restRequestMapper.readValue("{\"at\":\"2026-11-22T10:15:30.123Z\"}", Stamped.class).at())
                .isEqualTo(Instant.parse("2026-11-22T10:15:30.123Z"));
        assertThat(restRequestMapper.readValue("{\"at\":\"2026-11-22T10:15:30Z\"}", Stamped.class).at())
                .isEqualTo(Instant.parse("2026-11-22T10:15:30Z"));
        // An offset is a different notation for the same moment.
        assertThat(restRequestMapper.readValue("{\"at\":\"2026-11-22T15:45:30.123+05:30\"}", Stamped.class).at())
                .isEqualTo(Instant.parse("2026-11-22T10:15:30.123Z"));
    }
}
