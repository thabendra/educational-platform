package com.sparta.platform.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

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

import com.sparta.platform.core.id.Ids;

/**
 * The relay's claim on a real PostgreSQL (PLT-04 sub-problem 2): SKIP LOCKED plus a lease, so pods never take
 * the same rows and nobody waits. AC-5 and AC-6, database half.
 */
@Testcontainers
class OutboxStoreTest {

    private static final Duration LEASE = Duration.ofSeconds(30);

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("outbox").withUsername("outbox").withPassword("test-only-password");

    static DriverManagerDataSource dataSource;
    static JdbcTemplate jdbc;
    static OutboxStore store;

    @BeforeAll
    static void migrate() {
        Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
                .locations("classpath:db/common", "classpath:db/outbox").load().migrate();
        dataSource = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        store = new OutboxStore(new NamedParameterJdbcTemplate(dataSource), new DataSourceTransactionManager(dataSource));
    }

    @BeforeEach
    void empty() {
        jdbc.execute("TRUNCATE outbox");
    }

    /** Writes {@code n} due rows, oldest first, and returns their ids in that order. */
    private static List<UUID> rows(int n) {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            ids.add(Ids.newId());
        }
        jdbc.batchUpdate("""
                INSERT INTO outbox (id, destination, type, schema_version, aggregate_id, aggregate_version, payload)
                VALUES (?, 'topic:sparta-video-events', 'test.ping', 1, ?, 0, '{"n": 1}')""",
                ids, 500, (ps, id) -> {
                    ps.setObject(1, id);
                    ps.setObject(2, UUID.randomUUID());
                });
        return ids;
    }

    private static List<UUID> ids(List<OutboxRow> rows) {
        return rows.stream().map(OutboxRow::id).toList();
    }

    @Test
    void aClaimTakesAtMostTheBatchOldestFirst() {
        List<UUID> written = rows(5);
        assertThat(ids(store.claim(3, LEASE))).containsExactlyElementsOf(written.subList(0, 3));
        assertThat(ids(store.claim(3, LEASE))).containsExactlyElementsOf(written.subList(3, 5));
        assertThat(store.claim(3, LEASE)).isEmpty();
    }

    @Test
    void aClaimedRowCarriesEverythingTheRelaySends() {
        UUID id = rows(1).getFirst();
        jdbc.update("UPDATE outbox SET request_id = ?, attempts = 2 WHERE id = ?", UUID.fromString(
                "0190a1b2-0000-7000-8000-000000000001"), id);

        OutboxRow row = store.claim(10, LEASE).getFirst();
        assertThat(row.id()).isEqualTo(id);
        assertThat(row.destination()).isEqualTo("topic:sparta-video-events");
        assertThat(row.type()).isEqualTo("test.ping");
        assertThat(row.schemaVersion()).isEqualTo(1);
        assertThat(row.aggregateVersion()).isZero();
        assertThat(row.requestId()).hasToString("0190a1b2-0000-7000-8000-000000000001");
        assertThat(row.traceparent()).isNull();
        assertThat(row.payload()).isEqualTo("{\"n\": 1}");
        assertThat(row.occurredAt()).isNotNull();
        assertThat(row.attempts()).isEqualTo(2);
    }

    @Test
    void aClaimedRowIsHiddenUntilItsLeaseRunsOutThenClaimedAgain() throws Exception {       // AC-6, database half
        UUID id = rows(1).getFirst();
        assertThat(ids(store.claim(10, Duration.ofSeconds(1)))).containsExactly(id);

        // The pod "crashed": nobody marks the row. Not before the lease runs out ...
        assertThat(store.claim(10, LEASE)).isEmpty();
        Thread.sleep(1_200);
        // ... and then another pod takes the same eventId again.
        assertThat(ids(store.claim(10, LEASE))).containsExactly(id);
    }

    @Test
    void theLeaseIsSetWithTheDatabaseClock() {
        rows(1);
        store.claim(10, LEASE);
        Double seconds = jdbc.queryForObject(
                "SELECT EXTRACT(EPOCH FROM next_attempt_at - now()) FROM outbox", Double.class);
        assertThat(seconds).isBetween(28.0, 30.0);
    }

    @Test
    void publishedFailedAndBackingOffRowsAreNeverClaimed() {
        List<UUID> ids = rows(4);
        jdbc.update("UPDATE outbox SET published_at = now() WHERE id = ?", ids.get(0));
        jdbc.update("UPDATE outbox SET failed_at = now() WHERE id = ?", ids.get(1));
        jdbc.update("UPDATE outbox SET next_attempt_at = now() + interval '5 seconds' WHERE id = ?", ids.get(2));

        assertThat(ids(store.claim(10, LEASE))).containsExactly(ids.get(3));
    }

    @Test
    void aRowAnotherPodIsClaimingIsSkippedNotWaitedFor() throws Exception {
        List<UUID> ids = rows(3);
        // "Another pod" holds a lock on the oldest row in an open transaction.
        try (Connection other = dataSource.getConnection()) {
            other.setAutoCommit(false);
            try (var lock = other.prepareStatement("SELECT id FROM outbox WHERE id = ? FOR UPDATE")) {
                lock.setObject(1, ids.get(0));
                lock.executeQuery().close();
            }

            long start = System.nanoTime();
            List<UUID> claimed = ids(store.claim(10, LEASE));
            Duration took = Duration.ofNanos(System.nanoTime() - start);

            assertThat(claimed).containsExactly(ids.get(1), ids.get(2));
            assertThat(took).as("no waiting for the other pod's lock").isLessThan(Duration.ofSeconds(1));
            other.rollback();
        }
        assertThat(ids(store.claim(10, LEASE))).containsExactly(ids.get(0));
    }

    @Test
    void threePodsOnOneThousandRowsNeverTakeTheSameRow() throws Exception {                 // AC-5, database half
        rows(1_000);
        Set<UUID> taken = ConcurrentHashMap.newKeySet();
        List<UUID> twice = new ArrayList<>();
        var start = new CountDownLatch(1);

        try (var pods = Executors.newFixedThreadPool(3)) {
            List<Future<Integer>> claims = new ArrayList<>();
            for (int pod = 0; pod < 3; pod++) {
                claims.add(pods.submit(() -> {
                    start.await();
                    int mine = 0;
                    List<OutboxRow> batch;
                    while (!(batch = store.claim(100, LEASE)).isEmpty()) {
                        for (OutboxRow row : batch) {
                            if (!taken.add(row.id())) {
                                synchronized (twice) {
                                    twice.add(row.id());
                                }
                            }
                        }
                        mine += batch.size();
                    }
                    return mine;
                }));
            }
            start.countDown();
            int total = 0;
            for (Future<Integer> claim : claims) {
                total += claim.get();
            }
            assertThat(total).isEqualTo(1_000);
        }
        assertThat(twice).as("rows taken by two pods").isEmpty();
        assertThat(taken).hasSize(1_000);
        assertThat(store.claim(100, LEASE)).isEmpty();
    }

    // ── Mark (sub-problem 4) ──────────────────────────────────────────────────────────────────────────

    @Test
    void acceptedRowsArePublishedAndRefusedRowsBackOffInOneMark() {
        List<UUID> ids = rows(2);
        store.claim(10, LEASE);
        store.mark(Set.of(ids.get(0)), List.of(new OutboxStore.Refusal(ids.get(1), "NotFound: no such topic",
                Duration.ofMillis(400))));

        assertThat(jdbc.queryForObject("SELECT published_at IS NOT NULL FROM outbox WHERE id = ?", Boolean.class,
                ids.get(0))).isTrue();
        var refused = jdbc.queryForMap("SELECT attempts, last_error, published_at, "
                + "EXTRACT(EPOCH FROM next_attempt_at - now()) AS wait FROM outbox WHERE id = ?", ids.get(1));
        assertThat(refused).containsEntry("attempts", 1).containsEntry("last_error", "NotFound: no such topic")
                .containsEntry("published_at", null);
        assertThat(((Number) refused.get("wait")).doubleValue()).isBetween(0.2, 0.4);   // the backoff, not the lease
        // Published rows are never claimed again; the refused one is, once its wait is over.
        assertThat(store.claim(10, LEASE)).isEmpty();
    }

    @Test
    void aLongReasonIsCutTo500Characters() {
        UUID id = rows(1).getFirst();
        store.mark(Set.of(), List.of(new OutboxStore.Refusal(id, "e".repeat(2_000), Duration.ofSeconds(1))));
        assertThat(jdbc.queryForObject("SELECT length(last_error) FROM outbox", Integer.class)).isEqualTo(500);
    }

    @Test
    void aRowIsMarkedOnceEvenWhenTwoPodsMarkIt() {                                           // AC-5
        UUID id = rows(1).getFirst();
        store.mark(Set.of(id), List.of());
        var first = jdbc.queryForObject("SELECT published_at FROM outbox", java.time.OffsetDateTime.class);

        // A second pod (whose lease ran out) marks the same row: published or refused, nothing changes.
        store.mark(Set.of(id), List.of());
        store.mark(Set.of(), List.of(new OutboxStore.Refusal(id, "late", Duration.ofSeconds(1))));
        assertThat(jdbc.queryForObject("SELECT published_at FROM outbox", java.time.OffsetDateTime.class))
                .isEqualTo(first);
        var row = jdbc.queryForMap("SELECT attempts, last_error FROM outbox");
        assertThat(row).containsEntry("attempts", 0).containsEntry("last_error", null);
    }

    @Test
    void anEmptyMarkTouchesNothing() {
        rows(1);
        store.mark(Set.of(), List.of());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE published_at IS NULL", Long.class))
                .isEqualTo(1);
    }

    @Test
    void aWrongBatchOrLeaseIsRefused() {
        assertThatThrownBy(() -> store.claim(0, LEASE)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.claim(10, Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
    }
}
