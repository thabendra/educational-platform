package com.sparta.platform.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The message body and attributes of contracts/asyncapi/events.yaml (PLT-04 §4 message_format). */
class OutboxMessagesTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final OutboxMessages MESSAGES = new OutboxMessages(MAPPER);
    private static final UUID EVENT = UUID.fromString("0190a1b2-0000-7000-8000-00000000000e");
    private static final UUID AGGREGATE = UUID.fromString("0190a1b2-0000-7000-8000-00000000000a");
    private static final UUID REQUEST = UUID.fromString("0190a1b2-0000-7000-8000-00000000000f");

    private static OutboxRow row(String destination, UUID requestId, String traceparent) {
        return new OutboxRow(EVENT, destination, "video.published", 2, AGGREGATE, 7, requestId, traceparent,
                "{\"videoId\": \"v1\", \"n\": 3}", Instant.parse("2026-11-22T10:15:30.123456Z"), 0);
    }

    @Test
    void aTopicMessageIsTheEnvelope() {
        var message = MESSAGES.of(row("topic:sparta-video-events", REQUEST, null),
                Destination.parse("topic:sparta-video-events"));

        JsonNode body = MAPPER.readTree(message.body());
        assertThat(body.propertyNames()).containsExactly("eventId", "type", "schemaVersion", "occurredAt",
                "aggregateId", "aggregateVersion", "requestId", "payload");
        assertThat(body.get("eventId").asString()).isEqualTo(EVENT.toString());
        assertThat(body.get("type").asString()).isEqualTo("video.published");
        assertThat(body.get("schemaVersion").asInt()).isEqualTo(2);
        assertThat(body.get("occurredAt").asString()).isEqualTo("2026-11-22T10:15:30.123Z");   // 3 digits, UTC
        assertThat(body.get("aggregateId").asString()).isEqualTo(AGGREGATE.toString());
        assertThat(body.get("aggregateVersion").asLong()).isEqualTo(7);
        assertThat(body.get("requestId").asString()).isEqualTo(REQUEST.toString());
        // The payload is JSON inside the envelope, not a string.
        assertThat(body.get("payload").isObject()).isTrue();
        assertThat(body.get("payload")).isEqualTo(MAPPER.readTree("{\"videoId\": \"v1\", \"n\": 3}"));
    }

    @Test
    void withoutARequestTheEnvelopesRequestIdIsNull() {
        var message = MESSAGES.of(row("topic:sparta-video-events", null, null),
                Destination.parse("topic:sparta-video-events"));
        JsonNode body = MAPPER.readTree(message.body());
        assertThat(body.has("requestId")).isTrue();
        assertThat(body.get("requestId").isNull()).isTrue();
    }

    @Test
    void aQueueMessageIsThePayloadOnly() {
        var message = MESSAGES.of(row("queue:sparta-jobs", REQUEST, null), Destination.parse("queue:sparta-jobs"));
        assertThat(MAPPER.readTree(message.body())).isEqualTo(MAPPER.readTree("{\"videoId\": \"v1\", \"n\": 3}"));
    }

    @Test
    void bothCarryTypeSchemaVersionAndEventIdAndTheTraceWhenThereIsOne() {
        var message = MESSAGES.of(row("queue:sparta-jobs", null, null), Destination.parse("queue:sparta-jobs"));
        assertThat(message.attributes()).containsOnlyKeys("type", "schemaVersion", "eventId");
        assertThat(message.attributes().get("type")).containsExactly("String", "video.published");
        assertThat(message.attributes().get("schemaVersion")).containsExactly("Number", "2");
        assertThat(message.attributes().get("eventId")).containsExactly("String", EVENT.toString());

        String trace = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";
        var traced = MESSAGES.of(row("queue:sparta-jobs", null, trace), Destination.parse("queue:sparta-jobs"));
        assertThat(traced.attributes().get("traceparent")).containsExactly("String", trace);
    }

    @Test
    void theSizeCountsTheBodyAndEveryAttribute() {
        var message = MESSAGES.of(row("queue:sparta-jobs", null, null), Destination.parse("queue:sparta-jobs"));
        int attributes = ("type" + "String" + "video.published").length() + ("schemaVersion" + "Number" + "2").length()
                + ("eventId" + "String" + EVENT).length();
        assertThat(message.size()).isEqualTo(message.body().length() + attributes);
    }

    @Test
    void anEmailRowIsNotAnSnsOrSqsMessage() {
        assertThatThrownBy(() -> MESSAGES.of(row("email:password_changed", null, null),
                Destination.parse("email:password_changed"))).isInstanceOf(IllegalArgumentException.class);
    }
}
