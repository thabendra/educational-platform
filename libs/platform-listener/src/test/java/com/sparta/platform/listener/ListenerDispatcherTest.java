package com.sparta.platform.listener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.lang.reflect.UndeclaredThrowableException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.contracts.events.Channels;
import com.sparta.contracts.events.Envelope;
import com.sparta.contracts.events.EventTypes;
import com.sparta.contracts.events.ProcessingResult;
import com.sparta.contracts.events.VideoDeleted;
import com.sparta.contracts.events.VideoPublished;
import com.sparta.contracts.test.EventExamples;
import com.sparta.platform.listener.ListenerDispatcher.BrokenMessage;
import com.sparta.platform.listener.ListenerDispatcher.Result;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * From a queue message to a handler call, on a real PostgreSQL (PLT-05 sub-problem 2): the generated Envelope and its
 * payload record (CON-01), job and result messages without one, unknown fields (AC-8, CON-01 AC-6), duplicates, and
 * messages that can't be read. The messages are the examples of contracts/asyncapi/events.yaml.
 */
@Testcontainers
class ListenerDispatcherTest {

    private static final String EVENTS = Channels.NOTIFICATION_VIDEO_EVENTS;
    private static final String RESULTS = Channels.RESULTS;

    /** The platform's lenient mapper: unknown fields are ignored (NFR-CO-08). */
    private static final JsonMapper LENIENT = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("notification").withUsername("notification").withPassword("test-only-password");

    static JdbcTemplate jdbc;
    static HandlerRunner runner;

    /** A feature's handlers; they record what they were given and write a row. */
    static class Notices {
        final List<Object> calls = new CopyOnWriteArrayList<>();

        @SpartaListener(queue = EVENTS, type = EventTypes.Names.VIDEO_PUBLISHED)
        void onPublished(Envelope<VideoPublished> event) {
            calls.add(event);
            jdbc.update("INSERT INTO notice_test (event_id) VALUES (?)", event.eventId());
        }

        @SpartaListener(queue = EVENTS, type = EventTypes.Names.VIDEO_DELETED)
        void onDeleted(Envelope<VideoDeleted> event) throws IOException {
            throw new IOException("a checked failure");
        }

        @SpartaListener(queue = RESULTS, type = EventTypes.Names.PROCESSING_RESULT, dedupe = false)
        void onResult(ProcessingResult result) {
            calls.add(result);
        }
    }

    private Notices notices;
    private ListenerDispatcher dispatcher;

    @BeforeAll
    static void migrate() {
        Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
                .locations("classpath:db/common", "classpath:db/listener").load().migrate();
        var dataSource = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        runner = new HandlerRunner(new DataSourceTransactionManager(dataSource),
                new ProcessedEvents(new NamedParameterJdbcTemplate(dataSource)), Duration.ofSeconds(45));
        jdbc.execute("CREATE TABLE notice_test (id bigserial PRIMARY KEY, event_id uuid NOT NULL)");
    }

    @BeforeEach
    void setUp() {
        jdbc.execute("TRUNCATE processed_events, notice_test");
        notices = new Notices();
        var registry = new ListenerRegistry();
        registry.register(notices);
        dispatcher = new ListenerDispatcher(registry, runner, LENIENT);
    }

    private static Map<String, String> attributes(String type, UUID eventId) {
        return Map.of("type", type, "schemaVersion", "1", "eventId", eventId.toString());
    }

    /** The example of {@code type} in events.yaml, with its own eventId and the change {@code edit} makes. */
    static String example(String json, UUID eventId, Consumer<ObjectNode> edit) {
        ObjectNode message = (ObjectNode) LENIENT.readTree(json);
        if (eventId != null) {
            message.put("eventId", eventId.toString());
        }
        edit.accept(message);
        return message.toString();
    }

    static String example(String type, UUID eventId) {
        return example(EventExamples.of(type), eventId, message -> { });
    }

    private static long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    @Test
    void anEventReachesItsHandlerAsTheTypedEnvelope() {
        UUID eventId = UUID.randomUUID();
        String body = example("video.published", eventId);
        var result = dispatcher.dispatch(EVENTS, attributes("video.published", eventId), body);

        assertThat(result).isEqualTo(Result.OK);
        @SuppressWarnings("unchecked")
        var event = (Envelope<VideoPublished>) notices.calls.getFirst();
        var sent = LENIENT.readTree(body);
        assertThat(event.eventId()).isEqualTo(eventId);
        assertThat(event.type()).isEqualTo("video.published");
        assertThat(event.schemaVersion()).isEqualTo(1);
        assertThat(event.occurredAt()).isEqualTo(Instant.parse(sent.get("occurredAt").asString()));
        assertThat(event.aggregateId()).hasToString(sent.get("aggregateId").asString());
        assertThat(event.aggregateVersion()).isEqualTo(sent.get("aggregateVersion").asLong());
        assertThat(event.requestId()).hasToString(sent.get("requestId").asString());
        assertThat(event.payload()).isEqualTo(LENIENT.treeToValue(sent.get("payload"), VideoPublished.class));
        assertThat(event.payload().channelName()).isEqualTo("channelName example");
        assertThat(count("notice_test")).isEqualTo(1);
        assertThat(count("processed_events")).isEqualTo(1);
    }

    @Test
    void anUnknownFieldIsIgnored() {                                                         // AC-8, CON-01 AC-6
        UUID eventId = UUID.randomUUID();
        String body = example(EventExamples.withUnknownField("video.published"), eventId, message -> { });

        assertThat(dispatcher.dispatch(EVENTS, attributes("video.published", eventId), body)).isEqualTo(Result.OK);
        @SuppressWarnings("unchecked")
        var event = (Envelope<VideoPublished>) notices.calls.getFirst();
        assertThat(event.payload()).isEqualTo(
                LENIENT.treeToValue(LENIENT.readTree(EventExamples.of("video.published")).get("payload"),
                        VideoPublished.class));
    }

    @Test
    void aHigherSchemaVersionOfTheSameTypeIsHandled() {                // fields are only ever added (§7.1)
        UUID eventId = UUID.randomUUID();
        String body = example(EventExamples.of("video.published"), eventId, message -> {
            message.put("schemaVersion", 3);
            ((ObjectNode) message.get("payload")).putObject("addedInVersion3").putArray("nested").add(1).add(2);
        });
        Map<String, String> attributes = Map.of("type", "video.published", "schemaVersion", "3",
                "eventId", eventId.toString());

        assertThat(dispatcher.dispatch(EVENTS, attributes, body)).isEqualTo(Result.OK);
        assertThat(((Envelope<?>) notices.calls.getFirst()).schemaVersion()).isEqualTo(3);
    }

    @Test
    void theSameEventTwiceIsADuplicate() {
        UUID eventId = UUID.randomUUID();
        String body = example("video.published", eventId);
        assertThat(dispatcher.dispatch(EVENTS, attributes("video.published", eventId), body)).isEqualTo(Result.OK);
        assertThat(dispatcher.dispatch(EVENTS, attributes("video.published", eventId), body))
                .isEqualTo(Result.DUPLICATE);
        assertThat(notices.calls).hasSize(1);
    }

    @Test
    void aJobOrResultMessageIsTheBodyItselfWithoutAnEnvelope() {
        UUID eventId = UUID.randomUUID();
        String body = EventExamples.of("processing.result");
        ProcessingResult expected = LENIENT.readValue(body, ProcessingResult.class);

        assertThat(dispatcher.dispatch(RESULTS, attributes("processing.result", eventId), body)).isEqualTo(Result.OK);
        assertThat(dispatcher.dispatch(RESULTS, attributes("processing.result", eventId), body)).isEqualTo(Result.OK);
        assertThat(notices.calls).containsExactly(expected, expected);
        assertThat(expected.outcome()).isEqualTo(ProcessingResult.Outcome.DONE);
        assertThat(count("processed_events")).as("dedupe = false").isZero();
    }

    @Test
    void aTypeWithoutAHandlerIsReportedNotRun() {
        UUID eventId = UUID.randomUUID();
        assertThat(dispatcher.dispatch(EVENTS, attributes("video.upload_completed", eventId),
                example("video.upload_completed", eventId))).isEqualTo(Result.NO_HANDLER);
        assertThat(count("processed_events")).isZero();
    }

    @Test
    void aHandlersCheckedExceptionRollsBackAndReachesTheCaller() {
        UUID eventId = UUID.randomUUID();
        assertThatThrownBy(() -> dispatcher.dispatch(EVENTS, attributes("video.deleted", eventId),
                example("video.deleted", eventId)))
                .isInstanceOf(UndeclaredThrowableException.class).hasCauseInstanceOf(IOException.class);
        assertThat(count("processed_events")).isZero();
    }

    @Test
    void messagesThatCanNotBeReadAreBrokenAndNeverHandled() {
        UUID eventId = UUID.randomUUID();
        String good = example("video.published", eventId);
        Map<String, String> ok = attributes("video.published", eventId);

        assertBroken(Map.of("eventId", eventId.toString()), good, "no type attribute");
        assertBroken(Map.of("type", "video.published"), good, "no eventId attribute");
        assertBroken(Map.of("type", "video.published", "eventId", "42"), good, "not a UUID");
        assertBroken(ok, "not json at all", "can't be read");
        assertBroken(ok, "[1, 2]", "not an Envelope");
        assertBroken(ok, example(good, null, message -> message.remove("aggregateId")), "no aggregateId");
        assertBroken(ok, example(good, null, message -> message.putNull("payload")), "no payload");
        assertBroken(attributes("video.published", UUID.randomUUID()), good, "differs from the message attributes");
        assertBroken(ok, example(good, null, message ->
                ((ObjectNode) message.get("payload")).put("videoId", "not-a-uuid")), "can't be read");
        // A required number the record can't do without (a long) is missing: the message can't be read.
        assertBroken(ok, example(good, null, message ->
                ((ObjectNode) message.get("payload")).remove("channelNameVersion")), "can't be read");

        assertThat(notices.calls).isEmpty();
        assertThat(count("processed_events")).isZero();
    }

    private void assertBroken(Map<String, String> attributes, String body, String reason) {
        assertThatThrownBy(() -> dispatcher.dispatch(EVENTS, attributes, body))
                .isInstanceOf(BrokenMessage.class).hasMessageContaining(reason);
    }
}
