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

import com.sparta.platform.listener.ListenerDispatcher.BrokenMessage;
import com.sparta.platform.listener.ListenerDispatcher.Result;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * From a queue message to a handler call, on a real PostgreSQL (PLT-05 sub-problem 2): the Envelope and its payload,
 * job messages without one, unknown fields (AC-8), duplicates, and messages that can't be read.
 */
@Testcontainers
class ListenerDispatcherTest {

    private static final String EVENTS = "sparta-notification--video-events";
    private static final String RESULTS = "sparta-results";

    /** The platform's lenient mapper: unknown fields are ignored (NFR-CO-08). */
    private static final JsonMapper LENIENT = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("notification").withUsername("notification").withPassword("test-only-password");

    static JdbcTemplate jdbc;
    static HandlerRunner runner;

    record VideoPublished(UUID videoId, String title) {
    }

    record VideoProcessed(UUID videoId, String status) {
    }

    /** A feature's handlers; they record what they were given and write a row. */
    static class Notices {
        final List<Object[]> calls = new CopyOnWriteArrayList<>();

        @SpartaListener(queue = EVENTS, type = "video.published")
        void onPublished(Envelope envelope, VideoPublished payload) {
            calls.add(new Object[] {envelope, payload});
            jdbc.update("INSERT INTO notice_test (event_id) VALUES (?)", envelope.eventId());
        }

        @SpartaListener(queue = EVENTS, type = "video.deleted")
        void onDeleted(Envelope envelope, JsonNode payload) throws IOException {
            throw new IOException("a checked failure");
        }

        @SpartaListener(queue = RESULTS, type = "video.processed", dedupe = false)
        void onResult(VideoProcessed result) {
            calls.add(new Object[] {result});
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

    /** An Envelope as PLT-04's relay sends it, with {@code payload} as its JSON payload. */
    private static String envelope(UUID eventId, String type, String payload) {
        return """
                {"eventId":"%s","type":"%s","schemaVersion":1,"occurredAt":"2026-12-18T10:15:30.123Z",
                 "aggregateId":"0190a1b2-0000-7000-8000-00000000000a","aggregateVersion":4,
                 "requestId":"0190a1b2-0000-7000-8000-00000000000f","payload":%s}"""
                .formatted(eventId, type, payload);
    }

    private static long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    @Test
    void anEventReachesItsHandlerAsEnvelopeAndPayload() {
        UUID eventId = UUID.randomUUID();
        UUID videoId = UUID.randomUUID();
        var result = dispatcher.dispatch(EVENTS, attributes("video.published", eventId),
                envelope(eventId, "video.published", "{\"videoId\":\"" + videoId + "\",\"title\":\"Intro\"}"));

        assertThat(result).isEqualTo(Result.OK);
        Envelope envelope = (Envelope) notices.calls.getFirst()[0];
        assertThat(envelope.eventId()).isEqualTo(eventId);
        assertThat(envelope.type()).isEqualTo("video.published");
        assertThat(envelope.schemaVersion()).isEqualTo(1);
        assertThat(envelope.occurredAt()).isEqualTo(Instant.parse("2026-12-18T10:15:30.123Z"));
        assertThat(envelope.aggregateVersion()).isEqualTo(4);
        assertThat(envelope.requestId()).hasToString("0190a1b2-0000-7000-8000-00000000000f");
        assertThat(notices.calls.getFirst()[1]).isEqualTo(new VideoPublished(videoId, "Intro"));
        assertThat(count("notice_test")).isEqualTo(1);
        assertThat(count("processed_events")).isEqualTo(1);
    }

    @Test
    void anUnknownFieldIsIgnored() {                                                         // AC-8
        UUID eventId = UUID.randomUUID();
        String body = envelope(eventId, "video.published",
                "{\"videoId\":\"" + UUID.randomUUID() + "\",\"title\":\"Intro\",\"thumbnailUrl\":\"https://x\"}")
                .replace("\"schemaVersion\":1", "\"schemaVersion\":2,\"newEnvelopeField\":true");
        assertThat(dispatcher.dispatch(EVENTS, attributes("video.published", eventId), body)).isEqualTo(Result.OK);
        assertThat(notices.calls).hasSize(1);
    }

    @Test
    void aHigherSchemaVersionOfTheSameTypeIsHandled() {                // fields are only ever added (§7.1)
        UUID eventId = UUID.randomUUID();
        UUID videoId = UUID.randomUUID();
        String body = envelope(eventId, "video.published", "{\"videoId\":\"" + videoId + "\",\"title\":\"Intro\","
                + "\"addedInVersion3\":{\"nested\":[1,2]}}").replace("\"schemaVersion\":1", "\"schemaVersion\":3");
        Map<String, String> attributes = Map.of("type", "video.published", "schemaVersion", "3",
                "eventId", eventId.toString());
        assertThat(dispatcher.dispatch(EVENTS, attributes, body)).isEqualTo(Result.OK);
        assertThat(((Envelope) notices.calls.getFirst()[0]).schemaVersion()).isEqualTo(3);
        assertThat(notices.calls.getFirst()[1]).isEqualTo(new VideoPublished(videoId, "Intro"));
    }

    @Test
    void theSameEventTwiceIsADuplicate() {
        UUID eventId = UUID.randomUUID();
        String body = envelope(eventId, "video.published", "{\"videoId\":\"" + UUID.randomUUID() + "\"}");
        assertThat(dispatcher.dispatch(EVENTS, attributes("video.published", eventId), body)).isEqualTo(Result.OK);
        assertThat(dispatcher.dispatch(EVENTS, attributes("video.published", eventId), body))
                .isEqualTo(Result.DUPLICATE);
        assertThat(notices.calls).hasSize(1);
    }

    @Test
    void aJobOrResultMessageIsTheBodyItselfWithoutAnEnvelope() {
        UUID eventId = UUID.randomUUID();
        UUID videoId = UUID.randomUUID();
        String body = "{\"videoId\":\"" + videoId + "\",\"status\":\"READY\"}";
        assertThat(dispatcher.dispatch(RESULTS, attributes("video.processed", eventId), body)).isEqualTo(Result.OK);
        assertThat(dispatcher.dispatch(RESULTS, attributes("video.processed", eventId), body)).isEqualTo(Result.OK);
        assertThat(notices.calls).extracting(call -> call[0])
                .containsExactly(new VideoProcessed(videoId, "READY"), new VideoProcessed(videoId, "READY"));
        assertThat(count("processed_events")).as("dedupe = false").isZero();
    }

    @Test
    void aTypeWithoutAHandlerIsReportedNotRun() {
        UUID eventId = UUID.randomUUID();
        assertThat(dispatcher.dispatch(EVENTS, attributes("video.renamed", eventId),
                envelope(eventId, "video.renamed", "{}"))).isEqualTo(Result.NO_HANDLER);
        assertThat(count("processed_events")).isZero();
    }

    @Test
    void aHandlersCheckedExceptionRollsBackAndReachesTheCaller() {
        UUID eventId = UUID.randomUUID();
        assertThatThrownBy(() -> dispatcher.dispatch(EVENTS, attributes("video.deleted", eventId),
                envelope(eventId, "video.deleted", "{}")))
                .isInstanceOf(UndeclaredThrowableException.class).hasCauseInstanceOf(IOException.class);
        assertThat(count("processed_events")).isZero();
    }

    @Test
    void messagesThatCanNotBeReadAreBrokenAndNeverHandled() {
        UUID eventId = UUID.randomUUID();
        String good = envelope(eventId, "video.published", "{\"videoId\":\"" + UUID.randomUUID() + "\"}");
        Map<String, String> ok = attributes("video.published", eventId);

        assertBroken(Map.of("eventId", eventId.toString()), good, "no type attribute");
        assertBroken(Map.of("type", "video.published"), good, "no eventId attribute");
        assertBroken(Map.of("type", "video.published", "eventId", "42"), good, "not a UUID");
        assertBroken(ok, "not json at all", "can't be read");
        assertBroken(ok, "[1, 2]", "not an Envelope");
        assertBroken(ok, good.replace("\"aggregateId\"", "\"otherId\""), "no aggregateId");
        assertBroken(ok, good.replace("\"payload\":{", "\"payload\":null,\"x\":{"), "no payload");
        assertBroken(attributes("video.published", UUID.randomUUID()), good, "differs from the message attributes");
        assertBroken(ok, envelope(eventId, "video.published", "{\"videoId\":\"not-a-uuid\"}"), "can't be read");

        assertThat(notices.calls).isEmpty();
        assertThat(count("processed_events")).isZero();
    }

    private void assertBroken(Map<String, String> attributes, String body, String reason) {
        assertThatThrownBy(() -> dispatcher.dispatch(EVENTS, attributes, body))
                .isInstanceOf(BrokenMessage.class).hasMessageContaining(reason);
    }
}
