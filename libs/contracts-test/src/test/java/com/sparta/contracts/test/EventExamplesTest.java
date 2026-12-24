package com.sparta.contracts.test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import com.sparta.contracts.events.Envelope;
import com.sparta.contracts.events.EventType;
import com.sparta.contracts.events.EventTypes;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.json.JsonMapper;

/** The examples of every type (CON-01 AC-3, AC-6). */
class EventExamplesTest {

    /** The setting of the platform's lenientMapper that matters here (PLT-03): unknown fields are ignored. */
    private final JsonMapper lenient = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    static List<String> types() {
        return EventExamples.types();
    }

    static List<String> eventTypes() {
        return EventExamples.types().stream().filter(t -> EventSchemas.contract().enveloped(t)).toList();
    }

    @Test
    void thereIsAnExampleOfEveryMessageOfTheContract() {
        assertThat(types()).hasSize(32);
        assertThat(eventTypes()).hasSize(30);
        assertThat(types()).containsAll(EventTypes.all().stream().map(EventType::type).toList());
    }

    /** AC-3: every example is valid against its own schema. */
    @ParameterizedTest
    @MethodSource("types")
    void everyExampleIsValid(String type) {
        EventContract.assertValid(type, EventExamples.of(type));
    }

    /** AC-6: a payload with an unknown field is read by the generated record, and the field is ignored. */
    @ParameterizedTest
    @MethodSource("types")
    void anUnknownFieldIsReadAndIgnoredByTheGeneratedRecord(String type) {
        EventType<?> eventType = EventTypes.of(type).orElseThrow();
        JavaType javaType = eventType.enveloped()
                ? lenient.getTypeFactory().constructParametricType(Envelope.class, eventType.payloadClass())
                : lenient.constructType(eventType.payloadClass());

        Object today = lenient.readValue(EventExamples.of(type), javaType);
        Object newer = lenient.readValue(EventExamples.withUnknownField(type), javaType);

        assertThat(newer).isEqualTo(today);
    }

    @ParameterizedTest
    @MethodSource("eventTypes")
    void theUnknownFieldIsNotInTodaysContract(String type) {
        String json = EventExamples.withUnknownField(type);

        assertThat(json).contains("\"" + EventExamples.UNKNOWN_FIELD + "\"");
        assertThat(EventContract.problems(type, json)).anyMatch(p -> p.contains(EventExamples.UNKNOWN_FIELD));
    }

    @Test
    void anExampleIsTheSameOnEveryRun() {
        assertThat(EventExamples.of("video.published")).isEqualTo(EventExamples.of("video.published"));
    }

    @Test
    void anExampleFillsTheEnvelopeAndEveryField() {
        String json = EventExamples.of("processing.result");

        assertThat(json).doesNotContain("eventId");                     // a work-queue message has no envelope
        assertThat(json).contains("\"attempt\":1", "\"outcome\":\"DONE\"", "\"reason\":\"NOT_MP4\"",
                "\"qualities\":[", "\"durationSec\":1");

        String event = EventExamples.of("video.published");
        assertThat(event).contains("\"type\":\"video.published\"", "\"schemaVersion\":1",
                "\"occurredAt\":\"" + EventExamples.TIME + "\"", "\"channelName\":\"channelName example\"");
    }

    @Test
    void anUnknownTypeHasNoExample() {
        assertThatThrownBy(() -> EventExamples.of("video.nothing"))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("No message type video.nothing");
    }
}
