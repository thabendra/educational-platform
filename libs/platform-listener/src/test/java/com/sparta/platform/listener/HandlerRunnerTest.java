package com.sparta.platform.listener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionTimedOutException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.platform.listener.HandlerRunner.Outcome;

/**
 * Skipping duplicates on a real PostgreSQL migrated like a listening service (db/common, then db/listener):
 * PLT-05 AC-1, AC-2, AC-3, AC-5 and AC-9, database half (the SQS side comes with the containers).
 */
@Testcontainers
class HandlerRunnerTest {

    private static final String CONSUMER = "sparta-notification--video-events";
    private static final String TYPE = "video.published";

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("notification").withUsername("notification").withPassword("test-only-password");

    static JdbcTemplate jdbc;
    static DataSourceTransactionManager transactions;
    static ProcessedEvents processed;
    static HandlerRunner runner;

    @BeforeAll
    static void migrate() {
        Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
                .locations("classpath:db/common", "classpath:db/listener").load().migrate();
        var dataSource = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        transactions = new DataSourceTransactionManager(dataSource);
        processed = new ProcessedEvents(new NamedParameterJdbcTemplate(dataSource));
        runner = new HandlerRunner(transactions, processed, Duration.ofSeconds(45));
        // The feature's own table: one row per time the handler's work was done.
        jdbc.execute("CREATE TABLE notice_test (id bigserial PRIMARY KEY, event_id uuid NOT NULL)");
    }

    @BeforeEach
    void empty() {
        jdbc.execute("TRUNCATE processed_events, notice_test");
    }

    /** The feature's work: one notice row. */
    private static Runnable sendNotice(UUID eventId) {
        return () -> jdbc.update("INSERT INTO notice_test (event_id) VALUES (?)", eventId);
    }

    private static long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    @Test
    void aNewEventRunsTheHandlerAndIsMarkedInTheSameTransaction() {                         // AC-1
        UUID eventId = UUID.randomUUID();
        assertThat(runner.run(CONSUMER, eventId, TYPE, true, sendNotice(eventId))).isEqualTo(Outcome.OK);

        assertThat(count("notice_test")).isEqualTo(1);
        var row = jdbc.queryForMap("SELECT consumer, event_id, event_type FROM processed_events");
        assertThat(row).containsEntry("consumer", CONSUMER).containsEntry("event_id", eventId)
                .containsEntry("event_type", TYPE);
    }

    @Test
    void theSameEventThreeTimesRunsTheHandlerOnce() {                                       // AC-2
        UUID eventId = UUID.randomUUID();
        List<Outcome> outcomes = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            outcomes.add(runner.run(CONSUMER, eventId, TYPE, true, sendNotice(eventId)));
        }
        assertThat(outcomes).containsExactly(Outcome.OK, Outcome.DUPLICATE, Outcome.DUPLICATE);
        assertThat(count("notice_test")).isEqualTo(1);
        assertThat(count("processed_events")).isEqualTo(1);
    }

    @Test
    void anotherConsumerHandlesTheSameEventToo() {
        UUID eventId = UUID.randomUUID();
        runner.run(CONSUMER, eventId, TYPE, true, sendNotice(eventId));
        assertThat(runner.run("sparta-chat--video-events", eventId, TYPE, true, sendNotice(eventId)))
                .isEqualTo(Outcome.OK);
        assertThat(count("notice_test")).isEqualTo(2);
    }

    @Test
    void aHandlerThatThrowsLeavesNoMarkAndNoWorkSoTheRetryRunsIt() {                        // AC-3
        UUID eventId = UUID.randomUUID();
        var tries = new AtomicInteger();
        Runnable failsTwice = () -> {
            sendNotice(eventId).run();                                   // work done before the failure ...
            if (tries.incrementAndGet() <= 2) {
                throw new IllegalStateException("downstream not ready");
            }
        };

        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> runner.run(CONSUMER, eventId, TYPE, true, failsTwice))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(count("processed_events")).as("no mark after a failure").isZero();
            assertThat(count("notice_test")).as("... is rolled back with it").isZero();
        }
        assertThat(runner.run(CONSUMER, eventId, TYPE, true, failsTwice)).isEqualTo(Outcome.OK);
        assertThat(count("processed_events")).isEqualTo(1);
        assertThat(count("notice_test")).isEqualTo(1);
    }

    @Test
    void aHandlerThatIsSafeToRepeatRunsEveryTimeWithoutAMark() {                            // AC-9
        UUID eventId = UUID.randomUUID();
        assertThat(runner.run("sparta-results", eventId, "video.processed", false, sendNotice(eventId)))
                .isEqualTo(Outcome.OK);
        assertThat(runner.run("sparta-results", eventId, "video.processed", false, sendNotice(eventId)))
                .isEqualTo(Outcome.OK);
        assertThat(count("notice_test")).isEqualTo(2);
        assertThat(count("processed_events")).isZero();
    }

    @Test
    void theSameEventOnTwoPodsAtOnceIsHandledOnce() throws Exception {                      // AC-5
        UUID eventId = UUID.randomUUID();
        var start = new CountDownLatch(1);
        Runnable slowNotice = () -> {
            sendNotice(eventId).run();
            sleep(500);                                  // the other pod's INSERT waits on this one's key meanwhile
        };
        try (var pods = Executors.newFixedThreadPool(2)) {
            List<Future<Outcome>> both = new ArrayList<>();
            for (int pod = 0; pod < 2; pod++) {
                both.add(pods.submit(() -> {
                    start.await();
                    return runner.run(CONSUMER, eventId, TYPE, true, slowNotice);
                }));
            }
            start.countDown();
            assertThat(List.of(both.get(0).get(), both.get(1).get()))
                    .containsExactlyInAnyOrder(Outcome.OK, Outcome.DUPLICATE);
        }
        assertThat(count("notice_test")).isEqualTo(1);
    }

    @Test
    void whenTheFirstPodRollsBackTheSecondDoesTheWork() throws Exception {
        UUID eventId = UUID.randomUUID();
        var firstInserted = new CountDownLatch(1);
        try (var pods = Executors.newFixedThreadPool(2)) {
            Future<?> first = pods.submit(() -> runner.run(CONSUMER, eventId, TYPE, true, () -> {
                firstInserted.countDown();
                sleep(500);
                throw new IllegalStateException("crashed");
            }));
            firstInserted.await();
            Future<Outcome> second = pods.submit(() -> runner.run(CONSUMER, eventId, TYPE, true, sendNotice(eventId)));
            assertThatThrownBy(first::get).hasCauseInstanceOf(IllegalStateException.class);
            assertThat(second.get()).isEqualTo(Outcome.OK);
        }
        assertThat(count("notice_test")).isEqualTo(1);
        assertThat(count("processed_events")).isEqualTo(1);
    }

    @Test
    void aHandlerSlowerThanTheTimeoutRollsBack() {
        var quick = new HandlerRunner(transactions, processed, Duration.ofSeconds(1));
        UUID eventId = UUID.randomUUID();
        assertThatThrownBy(() -> quick.run(CONSUMER, eventId, TYPE, true, () -> {
            sleep(1_200);
            sendNotice(eventId).run();                   // the first statement after the deadline fails
        })).isInstanceOf(TransactionTimedOutException.class);
        assertThat(count("processed_events")).isZero();
        assertThat(count("notice_test")).isZero();
    }

    @Test
    void theMarkIsNeverWrittenOutsideAHandlersTransaction() {
        assertThatThrownBy(() -> processed.firstTime(CONSUMER, UUID.randomUUID(), TYPE))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThat(count("processed_events")).isZero();
    }

    @Test
    void aWrongConsumerOrTypeIsRefused() {
        UUID eventId = UUID.randomUUID();
        assertThatThrownBy(() -> runner.run("q".repeat(81), eventId, TYPE, true, () -> { }))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("consumer");
        assertThatThrownBy(() -> runner.run(CONSUMER, eventId, " ", true, () -> { }))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("event type");
        assertThatThrownBy(() -> runner.run(CONSUMER, null, TYPE, true, () -> { }))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("eventId");
    }

    @Test
    void theTableHasItsKeyThePurgeIndexAndEarlyAutovacuum() {
        assertThat(jdbc.queryForList("SELECT indexname FROM pg_indexes WHERE tablename = 'processed_events'",
                String.class)).contains("processed_events_pk", "processed_events_processed_at_idx");
        assertThat(jdbc.queryForObject("SELECT array_to_string(reloptions, ',') FROM pg_class "
                + "WHERE relname = 'processed_events'", String.class)).contains("autovacuum_vacuum_scale_factor=0.02");
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
