package com.sparta.platform.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.contracts.events.EventType;
import com.sparta.contracts.events.EventTypes;
import com.sparta.contracts.events.ProcessVideo;
import com.sparta.contracts.events.VideoPublished;
import com.sparta.platform.web.RequestIds;

import tools.jackson.databind.json.JsonMapper;

/**
 * The outbox writer on a real PostgreSQL migrated like a sending service (db/common, then db/outbox):
 * PLT-04 AC-1 (the database half: the row is saved with the change), AC-2, AC-3, AC-8.
 */
@Testcontainers
class OutboxTest {

    private static final String VIDEO_EVENTS = "topic:sparta-video-events";

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("outbox").withUsername("outbox").withPassword("test-only-password");

    static JdbcTemplate jdbc;
    static TransactionTemplate transaction;
    static Outbox outbox;

    @BeforeAll
    static void migrate() {
        Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
                .locations("classpath:db/common", "classpath:db/outbox").load().migrate();
        var dataSource = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        outbox = new Outbox(new NamedParameterJdbcTemplate(dataSource), JsonMapper.builder().build(), 65536);
        // A feature's own table, to show the change and its event are saved together.
        jdbc.execute("CREATE TABLE video_test (id uuid PRIMARY KEY, title text NOT NULL)");
    }

    @BeforeEach
    void empty() {
        jdbc.execute("TRUNCATE outbox, video_test");
    }

    @AfterEach
    void clearLogContext() {
        MDC.clear();
    }

    /** A feature's transaction: its change and its event, sent the typed way (CON-01). */
    private UUID saveVideoAndEvent(UUID videoId, String description) {
        jdbc.update("INSERT INTO video_test (id, title) VALUES (?, 'A video')", videoId);
        return outbox.add(EventTypes.VIDEO_PUBLISHED, videoId, 3, video(videoId, description));
    }

    static VideoPublished video(UUID videoId, String description) {
        return new VideoPublished(videoId, UUID.randomUUID(), "Tech Talks", 2, "A video", description, "thumb.jpg", 61,
                Instant.parse("2026-12-24T10:00:00Z"));
    }

    private long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    @Test
    void aCommitSavesTheChangeAndItsEventTogether() {                                        // AC-1
        UUID videoId = UUID.randomUUID();
        UUID eventId = transaction.execute(status -> saveVideoAndEvent(videoId, "D"));

        assertThat(count("video_test")).isEqualTo(1);
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM outbox");
        assertThat(row).containsEntry("id", eventId)
                .containsEntry("destination", VIDEO_EVENTS)                // from EventTypes.VIDEO_PUBLISHED
                .containsEntry("type", "video.published")
                .containsEntry("schema_version", 1)
                .containsEntry("aggregate_id", videoId)
                .containsEntry("aggregate_version", 3L)
                .containsEntry("attempts", 0)
                .containsEntry("published_at", null)
                .containsEntry("failed_at", null)
                .containsEntry("last_error", null)
                .containsEntry("traceparent", null);
        assertThat(jdbc.queryForMap("SELECT payload ->> 'videoId' AS video, payload ->> 'channelName' AS channel, "
                + "payload ->> 'publishedAt' AS published FROM outbox"))
                .containsEntry("video", videoId.toString())
                .containsEntry("channel", "Tech Talks")
                .containsEntry("published", "2026-12-24T10:00:00Z");
        assertThat(eventId.version()).as("eventId is a UUIDv7").isEqualTo(7);
        // Ready for the relay as soon as it is committed (the database clock decides).
        assertThat(jdbc.queryForObject("SELECT next_attempt_at <= now() AND occurred_at <= now() FROM outbox",
                Boolean.class)).isTrue();
    }

    @Test
    void aRollbackLeavesNeitherTheChangeNorItsEvent() {                                      // AC-2
        transaction.executeWithoutResult(status -> {
            saveVideoAndEvent(UUID.randomUUID(), "D");
            status.setRollbackOnly();
        });
        assertThat(count("video_test")).isZero();
        assertThat(count("outbox")).isZero();
    }

    @Test
    void withoutATransactionItThrowsAndWritesNothing() {                                     // AC-3
        UUID videoId = UUID.randomUUID();
        assertThatThrownBy(() -> outbox.add(EventTypes.VIDEO_PUBLISHED, videoId, 0, video(videoId, "D")))
                .isInstanceOf(IllegalTransactionStateException.class)
                .hasMessageContaining("needs the caller's transaction");
        assertThatThrownBy(() -> outbox.add(VIDEO_EVENTS, "video.published", 1, UUID.randomUUID(), 0, Map.of("n", 1)))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThat(count("outbox")).isZero();
    }

    @Test
    void theTypedAddTakesTheDestinationAndVersionFromTheContract() {                         // CON-01 flow step 4
        UUID videoId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        transaction.executeWithoutResult(status -> {
            outbox.add(EventTypes.VIDEO_PUBLISHED, videoId, 1, video(videoId, "D"));
            outbox.add(EventTypes.PROCESS_VIDEO, videoId, 1,
                    new ProcessVideo(jobId, videoId, 1, "raw/v/source.mp4", "raw/v/thumbnail.jpg", null));
        });

        assertThat(jdbc.queryForList("SELECT destination || ' ' || type || ' ' || schema_version FROM outbox ORDER BY id",
                String.class)).containsExactly(
                "topic:sparta-video-events video.published " + EventTypes.VIDEO_PUBLISHED.schemaVersion(),
                "queue:sparta-jobs process.video 1");
    }

    @Test
    void theTypedAddRefusesAMissingTypeIdOrPayload() {
        UUID id = UUID.randomUUID();
        transaction.executeWithoutResult(status -> {
            assertThatThrownBy(() -> outbox.add((EventType<VideoPublished>) null, id, 0, video(id, "D")))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("constant of EventTypes");
            assertThatThrownBy(() -> outbox.add(EventTypes.VIDEO_PUBLISHED, null, 0, video(id, "D")))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("aggregateId");
            assertThatThrownBy(() -> outbox.add(EventTypes.VIDEO_PUBLISHED, id, 0, null))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("payload");
        });
        assertThat(count("outbox")).isZero();
    }

    @Test
    void aPayloadOver64KbThrowsAndTheWholeTransactionRollsBack() {                           // AC-8
        String seventyKb = "x".repeat(70 * 1024);
        assertThatThrownBy(() -> transaction.executeWithoutResult(status ->
                saveVideoAndEvent(UUID.randomUUID(), seventyKb)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("video.published")
                .hasMessageContaining("the limit is 65536 (sparta.outbox.max-payload-bytes)")
                .hasMessageNotContaining("xxxx");                                  // the payload is never shown
        assertThat(count("video_test")).isZero();
        assertThat(count("outbox")).isZero();
    }

    @Test
    void aPayloadOfExactlyTheLimitIsAccepted() {
        var small = new Outbox(new NamedParameterJdbcTemplate(jdbc.getDataSource()), JsonMapper.builder().build(), 20);
        // A JSON string is its text plus 2 quotes: 18 characters = 20 bytes, 19 = 21 bytes.
        transaction.executeWithoutResult(status ->
                small.add(VIDEO_EVENTS, "video.published", 1, UUID.randomUUID(), 0, "a".repeat(18)));
        assertThatThrownBy(() -> transaction.executeWithoutResult(status ->
                small.add(VIDEO_EVENTS, "video.published", 1, UUID.randomUUID(), 0, "a".repeat(19))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("is 21 bytes");
        assertThat(count("outbox")).isEqualTo(1);
    }

    @Test
    void theRequestIdOfTheLogContextIsKept() {                                               // AC-10, request part
        String requestId = RequestIds.newId();
        MDC.put(RequestIds.MDC_KEY, requestId);
        transaction.execute(status -> saveVideoAndEvent(UUID.randomUUID(), "D"));
        assertThat(jdbc.queryForObject("SELECT request_id FROM outbox", UUID.class)).hasToString(requestId);
    }

    @Test
    void theRequestsTraceIsKeptAndOutsideATraceNothingIs() {                                // AC-10, trace part
        var sdk = io.opentelemetry.sdk.OpenTelemetrySdk.builder()
                .setTracerProvider(io.opentelemetry.sdk.trace.SdkTracerProvider.builder().build()).build();
        var request = sdk.getTracer("test").spanBuilder("POST /videos").startSpan();
        try (var _ = request.makeCurrent()) {
            transaction.execute(status -> saveVideoAndEvent(UUID.randomUUID(), "D"));
        } finally {
            request.end();
            sdk.close();
        }
        transaction.execute(status -> saveVideoAndEvent(UUID.randomUUID(), "D2"));   // no trace

        assertThat(jdbc.queryForList("SELECT traceparent FROM outbox ORDER BY id", String.class)).containsExactly(
                "00-" + request.getSpanContext().getTraceId() + "-" + request.getSpanContext().getSpanId() + "-01",
                null);
    }

    @Test
    void outsideARequestTheRequestIdIsEmpty() {
        MDC.put(RequestIds.MDC_KEY, "not-a-uuid");
        transaction.execute(status -> saveVideoAndEvent(UUID.randomUUID(), "D"));
        MDC.clear();
        transaction.execute(status -> saveVideoAndEvent(UUID.randomUUID(), "D2"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE request_id IS NULL", Long.class)).isEqualTo(2);
    }

    @Test
    void theThreeKindsOfDestinationAreAccepted() {
        transaction.executeWithoutResult(status -> {
            outbox.add("topic:sparta-video-events", "video.published", 1, UUID.randomUUID(), 0, Map.of());
            outbox.add("queue:sparta-jobs", "processVideo", 1, UUID.randomUUID(), 0, Map.of());
            outbox.add("email:password_changed", "email.password_changed", 1, UUID.randomUUID(), 0, Map.of());
        });
        assertThat(count("outbox")).isEqualTo(3);
    }

    @Test
    void aWrongDestinationIsRefusedNamingItBeforeTheDatabaseSeesIt() {
        for (String wrong : new String[] {"topic:Video", "sparta-video-events", "queue:other-jobs", "email:Bad-Name",
                "topic:sparta-" + "a".repeat(80)}) {
            assertThatThrownBy(() -> transaction.executeWithoutResult(status ->
                    outbox.add(wrong, "video.published", 1, UUID.randomUUID(), 0, Map.of())))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(wrong);
        }
        assertThat(count("outbox")).isZero();
    }

    @Test
    void theDatabaseRefusesAWrongDestinationToo() {
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO outbox (id, destination, type, schema_version, aggregate_id, aggregate_version, payload)
                VALUES (gen_random_uuid(), 'topic:Video', 't', 1, gen_random_uuid(), 0, '{}')"""))
                .hasMessageContaining("outbox_destination_ck");
    }

    @Test
    void aWrongTypeVersionOrIdIsRefused() {
        UUID id = UUID.randomUUID();
        transaction.executeWithoutResult(status -> {
            assertThatThrownBy(() -> outbox.add(VIDEO_EVENTS, " ", 1, id, 0, Map.of()))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("event type");
            assertThatThrownBy(() -> outbox.add(VIDEO_EVENTS, "t".repeat(65), 1, id, 0, Map.of()))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("event type");
            assertThatThrownBy(() -> outbox.add(VIDEO_EVENTS, "video.published", 0, id, 0, Map.of()))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("schemaVersion");
            assertThatThrownBy(() -> outbox.add(VIDEO_EVENTS, "video.published", 1, null, 0, Map.of()))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("aggregateId");
            assertThatThrownBy(() -> outbox.add(VIDEO_EVENTS, "video.published", 1, id, 0, null))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("payload");
        });
    }

    @Test
    void theTableHasThePollAndPurgeIndexesAndEarlyAutovacuum() {
        assertThat(jdbc.queryForList("SELECT indexname FROM pg_indexes WHERE tablename = 'outbox'", String.class))
                .contains("outbox_pk", "outbox_unpublished_idx", "outbox_published_idx");
        assertThat(jdbc.queryForObject("SELECT array_to_string(reloptions, ',') FROM pg_class WHERE relname = 'outbox'",
                String.class)).contains("autovacuum_vacuum_scale_factor=0.01", "autovacuum_analyze_scale_factor=0.02");
    }

    // ── Wired by Spring, as in a service ──────────────────────────────────────────────────────────────

    private static final String[] SETTINGS = {
            "sparta.outbox.poll-interval-ms=200", "sparta.outbox.batch-size=100",
            "sparta.outbox.publish-timeout-ms=2000", "sparta.outbox.lease-sec=30",
            "sparta.outbox.retry-backoff-max-ms=5000", "sparta.outbox.alert-age-sec=60",
            "sparta.outbox.max-payload-bytes=65536", "sparta.outbox.published-retention-days=7",
            "sparta.outbox.email-retry-minutes=1,5,30,60", "sparta.outbox.email-give-up-hours=24",
            "spring.application.name=test"};

    private ApplicationContextRunner service() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration.class,
                        org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration.class,
                        org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration.class,
                        org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration.class,
                        org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration.class,
                        com.sparta.platform.json.SpartaJsonConfiguration.class,
                        OutboxAutoConfiguration.class))
                .withPropertyValues(SETTINGS)
                .withPropertyValues("spring.datasource.url=" + DB.getJdbcUrl(),
                        "spring.datasource.username=" + DB.getUsername(),
                        "spring.datasource.password=" + DB.getPassword());
    }

    @Test
    void inAServiceTheWriterRefusesOutsideATransactionThroughItsProxyAndWritesInsideOne() {   // AC-1, AC-3
        service().run(context -> {
            assertThat(context).hasNotFailed();
            Outbox bean = context.getBean(Outbox.class);
            UUID videoId = UUID.randomUUID();
            assertThatThrownBy(() -> bean.add(VIDEO_EVENTS, "video.published", 1, UUID.randomUUID(), 0, Map.of()))
                    .isInstanceOf(IllegalTransactionStateException.class)
                    .hasMessageContaining("propagation 'mandatory'");
            assertThatThrownBy(() -> bean.add(EventTypes.VIDEO_PUBLISHED, videoId, 0, video(videoId, "D")))
                    .isInstanceOf(IllegalTransactionStateException.class)
                    .hasMessageContaining("propagation 'mandatory'");
            context.getBean(TransactionTemplate.class).executeWithoutResult(status ->
                    bean.add(EventTypes.VIDEO_PUBLISHED, videoId, 0, video(videoId, "D")));
        });
        assertThat(count("outbox")).isEqualTo(1);
    }

    @Test
    void aMissingSettingStopsStartUpNamingIt() {
        service().withPropertyValues("sparta.outbox.max-payload-bytes=").run(context ->
                assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("sparta.outbox.max-payload-bytes"));
    }

    @Test
    void theMigrateOnlyRunAndAServiceWithoutADatabaseGetNoOutbox() {
        service().withPropertyValues("sparta.migrate-only=true").run(context ->
                assertThat(context).hasNotFailed().doesNotHaveBean(Outbox.class));
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(OutboxAutoConfiguration.class))
                .withPropertyValues(SETTINGS)
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(Outbox.class));
    }
}
