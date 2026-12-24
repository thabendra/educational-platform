package com.sparta.platform.listener;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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

import com.sparta.contracts.events.Envelope;
import com.sparta.contracts.events.EventTypes;
import com.sparta.contracts.events.VideoDeleted;
import com.sparta.contracts.events.VideoPublished;
import com.sparta.contracts.test.EventExamples;
import com.sparta.platform.jobs.JobContext;
import com.sparta.platform.jobs.PurgeRegistration;
import com.sparta.platform.jobs.PurgeRunner;
import com.sparta.platform.jobs.testing.PurgeChecks;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import tools.jackson.databind.json.JsonMapper;

/**
 * Clean up and watch (PLT-05 sub-problem 7) on a real PostgreSQL: the nightly processed_events purge through PLT-07's
 * runner (AC-10) and the listener metrics as Prometheus shows them (AC-2).
 */
@Testcontainers
class ListenerCleanupAndMetricsTest {

    private static final String QUEUE = "sparta-chat--video-events";
    private static final PurgeRegistration PURGE =
            ListenerAutoConfiguration.processedEventsPurge("chat", Duration.ofDays(15));

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("chat").withUsername("chat").withPassword("test-only-password");

    static JdbcTemplate jdbc;
    static NamedParameterJdbcTemplate named;
    static DataSourceTransactionManager transactions;
    static PurgeRunner purges;

    @BeforeAll
    static void migrate() {
        Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
                .locations("classpath:db/common", "classpath:db/listener").load().migrate();
        var dataSource = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        named = new NamedParameterJdbcTemplate(dataSource);
        transactions = new DataSourceTransactionManager(dataSource);
        // The catalogue's purge settings: batches of 1,000, no pause needed here, 60 min max, 60 s statements.
        purges = new PurgeRunner(jdbc, transactions, 1_000, Duration.ZERO, Duration.ofMinutes(60),
                Duration.ofSeconds(60));
    }

    @BeforeEach
    void empty() {
        jdbc.execute("TRUNCATE processed_events");
    }

    /** {@code n} processed_events rows handled {@code age} ago. */
    private static void processed(int n, Duration age) {
        jdbc.update("""
                INSERT INTO processed_events (consumer, event_id, event_type, processed_at)
                SELECT ?, gen_random_uuid(), 'video.published', now() - make_interval(secs => ?)
                FROM generate_series(1, ?)""", QUEUE, (double) age.toSeconds(), n);
    }

    /** Records the batch sizes PLT-07's runner reports. */
    private static final class Batches implements JobContext {
        final List<Long> sizes = new CopyOnWriteArrayList<>();

        @Override
        public String jobName() {
            return PURGE.name();
        }

        @Override
        public boolean shouldStop() {
            return false;
        }

        @Override
        public void reportProgress(long rows) {
            sizes.add(rows);
        }
    }

    @Test
    void rowsOlderThan15DaysAreDeletedInBatchesAndNewerRowsStay() {                         // AC-10
        processed(2_200, Duration.ofDays(16));
        processed(300, Duration.ofDays(14));

        var batches = new Batches();
        assertThat(purges.run(PURGE, batches)).isEqualTo(2_200);
        assertThat(batches.sizes).containsExactly(1_000L, 1_000L, 200L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_events", Long.class)).isEqualTo(300);
    }

    @Test
    void thePurgeNamesATimeColumnWithItsOwnIndexAndKeepsNewerRows() {                        // PLT-07 AC-11
        assertThat(PURGE.name()).isEqualTo("chat.purge-processed-events");
        PurgeChecks.assertIndexed(jdbc, PURGE);
        PurgeChecks.assertNewerRowsStay(jdbc, purges, PURGE, age -> processed(1, age));
    }

    // ── Metrics ─────────────────────────────────────────────────────────────────────────────────────────

    static class Handlers {
        @SpartaListener(queue = QUEUE, type = EventTypes.Names.VIDEO_PUBLISHED)
        void onPublished(Envelope<VideoPublished> event) {
        }

        @SpartaListener(queue = QUEUE, type = EventTypes.Names.VIDEO_DELETED)
        void onDeleted(Envelope<VideoDeleted> event) {
            throw new IllegalStateException("a bug");
        }
    }

    private static double value(String scrape, String series) {
        Matcher m = Pattern.compile("(?m)^" + Pattern.quote(series) + " (\\S+)$").matcher(scrape);
        assertThat(m.find()).as("series %s in%n%s", series, scrape).isTrue();
        return Double.parseDouble(m.group(1));
    }

    /** The example of a type of events.yaml; a made-up type (no handler) gets an Envelope with an empty payload. */
    private static String envelope(UUID eventId, String type) {
        if (EventExamples.types().contains(type)) {
            return ListenerDispatcherTest.example(type, eventId);
        }
        return """
                {"eventId":"%s","type":"%s","schemaVersion":1,"occurredAt":"2026-12-18T10:15:30.123Z",
                 "aggregateId":"%s","aggregateVersion":1,"requestId":null,"payload":{}}"""
                .formatted(eventId, type, UUID.randomUUID());
    }

    @Test
    void everyMessageIsCountedByWhatHappenedAndTimed() {                                     // AC-2
        var prometheus = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        var registry = new ListenerRegistry();
        registry.register(new Handlers());
        var runner = new HandlerRunner(transactions, new ProcessedEvents(named), Duration.ofSeconds(45));
        var handling = new MessageHandling(new ListenerDispatcher(registry, runner, JsonMapper.builder().build()),
                QueueContract.load(), new ListenerMetrics(prometheus));

        UUID eventId = UUID.randomUUID();
        Map<String, String> published = Map.of("type", "video.published", "eventId", eventId.toString());
        for (int i = 0; i < 3; i++) {                                             // the same event 3 times
            handling.handle(QUEUE, published, envelope(eventId, "video.published"), 1);
        }
        UUID deleted = UUID.randomUUID();
        handling.handle(QUEUE, Map.of("type", "video.deleted", "eventId", deleted.toString()),
                envelope(deleted, "video.deleted"), 1);
        UUID renamed = UUID.randomUUID();
        handling.handle(QUEUE, Map.of("type", "video.renamed", "eventId", renamed.toString()),
                envelope(renamed, "video.renamed"), 1);
        handling.handle(QUEUE, Map.of("eventId", UUID.randomUUID().toString()), "{}", 1);   // no type: broken

        String scrape = prometheus.scrape();
        String series = "listener_messages_total{queue=\"" + QUEUE + "\",result=\"%s\",type=\"%s\"}";
        assertThat(value(scrape, series.formatted("ok", "video.published"))).isEqualTo(1);
        assertThat(value(scrape, series.formatted("duplicate", "video.published"))).isEqualTo(2);
        assertThat(value(scrape, series.formatted("failed", "video.deleted"))).isEqualTo(1);
        assertThat(value(scrape, series.formatted("no_handler", "video.renamed"))).isEqualTo(1);
        assertThat(value(scrape, series.formatted("failed", "unknown"))).isEqualTo(1);
        assertThat(value(scrape, "listener_handle_seconds_count{queue=\"" + QUEUE + "\",type=\"video.published\"}"))
                .isEqualTo(3);
    }
}
