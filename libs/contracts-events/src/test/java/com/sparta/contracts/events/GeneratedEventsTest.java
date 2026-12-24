package com.sparta.contracts.events;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The generated classes against contracts/asyncapi/events.yaml itself (CON-01 AC-2): one type per message with its
 * name and schemaVersion, every channel as a constant, and the records reading real JSON.
 */
class GeneratedEventsTest {

    private static Map<String, Object> messages;
    private static Map<String, Object> channels;

    /** Unknown fields are ignored, like the platform's lenient mapper (PLT-03). */
    private final JsonMapper mapper = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    @BeforeAll
    @SuppressWarnings("unchecked")
    static void readContract() throws IOException {
        var options = new LoaderOptions();
        options.setMaxAliasesForCollections(10_000);
        String text = Files.readString(Path.of(System.getProperty("sparta.events-contract")), StandardCharsets.UTF_8);
        Map<String, Object> root = new Yaml(new SafeConstructor(options)).load(text);
        messages = (Map<String, Object>) ((Map<String, Object>) root.get("components")).get("messages");
        channels = (Map<String, Object>) root.get("channels");
    }

    @Test
    void oneTypePerMessageOfTheContract() {
        List<String> inContract = messages.values().stream()
                .map(m -> (String) ((Map<?, ?>) m).get("name"))
                .toList();

        assertThat(EventTypes.all()).extracting(EventType::type).containsExactlyElementsOf(inContract);
        assertThat(EventTypes.all()).filteredOn(EventType::enveloped).hasSize(30);
        assertThat(EventTypes.all()).filteredOn(t -> !t.enveloped()).extracting(EventType::type)
                .containsExactly("process.video", "processing.result");
    }

    @Test
    void namesMatchTheTypedConstants() throws ReflectiveOperationException {
        for (Field name : constants(EventTypes.Names.class)) {
            EventType<?> type = (EventType<?>) EventTypes.class.getField(name.getName()).get(null);
            assertThat(type.type()).isEqualTo(name.get(null));
        }
        assertThat(constants(EventTypes.Names.class)).hasSize(EventTypes.all().size());
    }

    @Test
    void everyChannelIsAConstant() {
        List<Object> addresses = channels.values().stream().map(c -> (Object) ((Map<?, ?>) c).get("address")).toList();
        List<Object> constants = Arrays.stream(Channels.class.getFields()).map(GeneratedEventsTest::value).toList();

        assertThat(constants).containsExactlyInAnyOrderElementsOf(addresses);
        assertThat(Channels.NOTIFICATION_VIDEO_EVENTS).isEqualTo("sparta-notification--video-events");
    }

    @Test
    void eventsGoToTheirSendersTopicAndJobsToTheirQueue() {
        assertThat(EventTypes.VIDEO_PUBLISHED.destination()).isEqualTo("topic:sparta-video-events");
        assertThat(EventTypes.ACCOUNT_CREATED.destination()).isEqualTo("topic:sparta-account-events");
        assertThat(EventTypes.PROCESS_VIDEO.destination()).isEqualTo("queue:sparta-jobs");
        assertThat(EventTypes.PROCESSING_RESULT.destination()).isEqualTo("queue:sparta-results");
        assertThat(EventTypes.of("video.published")).containsSame(EventTypes.VIDEO_PUBLISHED);
        assertThat(EventTypes.of("video.nothing")).isEmpty();
        assertThat(EventTypes.of(null)).isEmpty();
    }

    @Test
    void anEnvelopeWithItsPayloadReadsIntoTheRecords() {
        UUID videoId = UUID.randomUUID();
        String json = """
                {"eventId":"%s","type":"video.published","schemaVersion":1,"occurredAt":"2026-12-24T10:00:00Z",
                 "aggregateId":"%s","aggregateVersion":3,"requestId":null,
                 "payload":{"videoId":"%s","vendorId":"%s","channelName":"Tech Talks","channelNameVersion":2,
                            "title":"T","description":"D","thumbKey":"k","durationSec":61,
                            "publishedAt":"2026-12-24T10:00:00Z"}}
                """.formatted(UUID.randomUUID(), videoId, videoId, UUID.randomUUID());

        var envelope = mapper.readValue(json, mapper.getTypeFactory()
                .constructParametricType(Envelope.class, VideoPublished.class));
        @SuppressWarnings("unchecked")
        var published = ((Envelope<VideoPublished>) envelope).payload();

        assertThat(published.videoId()).isEqualTo(videoId);
        assertThat(published.channelName()).isEqualTo("Tech Talks");
        assertThat(published.channelNameVersion()).isEqualTo(2L);
    }

    @Test
    void anEnumValueNewerThanTheCodeIsUnknownNotAnError() {
        String json = """
                {"jobId":"%s","videoId":"%s","attempt":1,"outcome":"PAUSED","reason":"TOO_LONG"}
                """.formatted(UUID.randomUUID(), UUID.randomUUID());

        ProcessingResult result = mapper.readValue(json, ProcessingResult.class);

        assertThat(result.outcome()).isEqualTo(ProcessingResult.Outcome.UNKNOWN);
        assertThat(result.reason()).isEqualTo(ProcessingResult.Reason.UNKNOWN);
        assertThat(result.durationSec()).isNull();
    }

    @Test
    void enumsAreWrittenAndReadAsTheirSentValues() {
        var result = new ProcessingResult(UUID.randomUUID(), UUID.randomUUID(), 2, ProcessingResult.Outcome.REJECTED,
                ProcessingResult.Reason.NOT_MP4, null, null, null, List.of(), null, null, null);

        String json = mapper.writeValueAsString(result);

        assertThat(json).contains("\"outcome\":\"REJECTED\"", "\"reason\":\"NOT_MP4\"");
        assertThat(mapper.readValue(json, ProcessingResult.class)).isEqualTo(result);
        String done = json.replace("\"REJECTED\"", "\"DONE\"").replace("\"NOT_MP4\"", "null");
        assertThat(mapper.readValue(done, ProcessingResult.class).reason()).isNull();
    }

    private static List<Field> constants(Class<?> type) {
        return Arrays.stream(type.getFields())
                .filter(f -> Modifier.isStatic(f.getModifiers()) && f.getType() == String.class)
                .toList();
    }

    private static Object value(Field field) {
        try {
            return field.get(null);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }
}
