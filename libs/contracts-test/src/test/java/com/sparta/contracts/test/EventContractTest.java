package com.sparta.contracts.test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** A message that differs from events.yaml fails, saying where and why. */
class EventContractTest {

    private final String published = EventExamples.of("video.published");

    @Test
    void aValidEventAndAValidWorkMessagePass() {
        assertThatCode(() -> EventContract.assertValid("video.published", published)).doesNotThrowAnyException();
        assertThatCode(() -> EventContract.assertValid("process.video", EventExamples.of("process.video")))
                .doesNotThrowAnyException();
        assertThat(EventContract.problems("video.published", published)).isEmpty();
    }

    @Test
    void nullWhereTheContractDoesNotAllowItFailsNamingTheField() {
        String json = published.replace("\"channelName\":\"channelName example\"", "\"channelName\":null");

        assertThatThrownBy(() -> EventContract.assertValid("video.published", json))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("video.published does not match contracts/asyncapi/events.yaml")
                .hasMessageContaining("/payload/channelName")
                .hasMessageContaining("Message: " + json);
    }

    @Test
    void aMissingRequiredFieldFails() {
        String json = published.replace("\"title\":\"title example\",", "");

        assertThat(json).isNotEqualTo(published);
        assertThat(EventContract.problems("video.published", json)).anyMatch(p -> p.contains("title"));
    }

    @Test
    void aFieldTheContractDoesNotHaveFails() {
        String json = published.replace("\"title\":", "\"email\":\"someone@example.com\",\"title\":");

        assertThat(EventContract.problems("video.published", json)).anyMatch(p -> p.contains("email"));
    }

    @Test
    void aWrongFormatFails() {
        String eventId = published.substring(published.indexOf("\"eventId\":\"") + 11, published.indexOf("\"eventId\":\"") + 47);
        String badId = published.replace(eventId, "not-a-uuid");
        String badTime = published.replace("\"occurredAt\":\"" + EventExamples.TIME + "\"", "\"occurredAt\":\"yesterday\"");

        assertThat(EventContract.problems("video.published", badId)).anyMatch(p -> p.startsWith("/eventId: "));
        assertThat(EventContract.problems("video.published", badTime)).anyMatch(p -> p.startsWith("/occurredAt: "));
    }

    @Test
    void anotherTypesNameOrAWrongSchemaVersionFails() {
        assertThat(EventContract.problems("video.published", published.replace("\"schemaVersion\":1", "\"schemaVersion\":2")))
                .anyMatch(p -> p.startsWith("/schemaVersion: "));
        assertThat(EventContract.problems("video.deleted", published)).isNotEmpty();
    }

    @Test
    void anEnumValueTheContractDoesNotHaveFails() {
        String json = EventExamples.of("processing.result").replace("\"outcome\":\"DONE\"", "\"outcome\":\"PAUSED\"");

        assertThat(EventContract.problems("processing.result", json)).anyMatch(p -> p.startsWith("/outcome: "));
    }

    @Test
    void aMessageLargerThanTheQueuesTakeFails() {
        String big = published.replace("\"description example\"", "\"" + "x".repeat(70_000) + "\"");

        assertThat(EventContract.problems("video.published", big)).anyMatch(p -> p.contains("SNS and SQS take at most 65536"));
    }

    @Test
    void notJsonNullAndAnUnknownTypeFail() {
        assertThat(EventContract.problems("video.published", "{not json")).singleElement().asString()
                .startsWith("the message is not JSON");
        assertThat(EventContract.problems("video.published", null)).containsExactly("the message is null");
        assertThatThrownBy(() -> EventContract.assertValid("video.nothing", published))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("No message type video.nothing in contracts/asyncapi/events.yaml");
    }
}
