package com.sparta.platform.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import tools.jackson.databind.json.JsonMapper;

/**
 * The relay loop on a real PostgreSQL with a fake broker that can be switched off (PLT-04 sub-problem 4):
 * mark, backoff, the Option B pause, catch-up, several pods, a crash between send and mark, and shutdown.
 * AC-4, AC-5, AC-6 and AC-7, relay half (the real SNS/SQS end-to-end runs come in sub-problem 8).
 */
@Testcontainers
class OutboxRelayTest {

    private static final String VIDEO_EVENTS = "topic:sparta-video-events";
    private static final OutboxMetrics METRICS =
            new OutboxMetrics(new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    private static final String MISSING = "topic:sparta-missing-events";

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("outbox").withUsername("outbox").withPassword("test-only-password");

    static JdbcTemplate jdbc;
    static NamedParameterJdbcTemplate named;
    static DataSourceTransactionManager transactions;
    static Outbox outbox;
    static OutboxStore store;

    private final List<OutboxRelay> relays = new ArrayList<>();

    @BeforeAll
    static void migrate() {
        Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
                .locations("classpath:db/common", "classpath:db/outbox").load().migrate();
        var dataSource = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        named = new NamedParameterJdbcTemplate(dataSource);
        transactions = new DataSourceTransactionManager(dataSource);
        outbox = new Outbox(named, JsonMapper.builder().build(), 65536);
        store = new OutboxStore(named, transactions);
    }

    @BeforeEach
    void empty() {
        jdbc.execute("TRUNCATE outbox");
    }

    @AfterEach
    void stopRelays() throws InterruptedException {
        for (OutboxRelay relay : relays) {
            var stopped = new CountDownLatch(1);
            relay.stop(stopped::countDown);
            stopped.await(5, TimeUnit.SECONDS);
        }
    }

    /** Fast settings: poll 50 ms, batch 100, lease 30 s, backoff up to 1 s. */
    private static OutboxProperties settings(int batchSize, int leaseSec) {
        return new OutboxProperties(50, batchSize, 2000, leaseSec, 1000, 60, 65536, 7, List.of(1, 5, 30, 60), 24);
    }

    private OutboxRelay relay(FakeBroker broker, int batchSize, int leaseSec) {
        var relay = new OutboxRelay(store, broker, settings(batchSize, leaseSec), METRICS);
        relays.add(relay);
        return relay;
    }

    /** A broker that records what it got and refuses everything while it is "down" (and missing topics always). */
    static class FakeBroker extends OutboxSender {

        final List<UUID> received = new CopyOnWriteArrayList<>();
        final Map<UUID, Long> receivedAtNanos = new ConcurrentHashMap<>();
        final AtomicInteger calls = new AtomicInteger();
        volatile boolean down;
        volatile CountDownLatch inSend = new CountDownLatch(0);
        volatile CountDownLatch gate = new CountDownLatch(0);

        FakeBroker() {
            super(null, null, null, null, null, null, null, METRICS, null);
        }

        @Override
        Result send(List<OutboxRow> rows) {
            calls.incrementAndGet();
            inSend.countDown();
            try {
                gate.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            Set<UUID> accepted = new HashSet<>();
            Map<UUID, String> refused = new ConcurrentHashMap<>();
            for (OutboxRow row : rows) {
                if (down) {
                    refused.put(row.id(), "SdkClientException: Unable to execute HTTP request: Connection refused");
                } else if (row.destination().equals(MISSING)) {
                    refused.put(row.id(), "NotFound: Topic does not exist");
                } else {
                    received.add(row.id());
                    receivedAtNanos.putIfAbsent(row.id(), System.nanoTime());
                    accepted.add(row.id());
                }
            }
            return new Result(accepted, refused);
        }
    }

    private static List<UUID> write(int n, String destination) {
        List<UUID> ids = new ArrayList<>();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            for (int i = 0; i < n; i++) {
                ids.add(outbox.add(destination, "test.ping", 1, UUID.randomUUID(), 0, Map.of("n", i)));
            }
        });
        return ids;
    }

    private static long count(String where) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE " + where, Long.class);
    }

    private static void await(String what, Duration within, BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + within.toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as(what + " within " + within).isLessThan(end);
            Thread.sleep(20);
        }
    }

    // ── One poll at a time: what the relay decides ──────────────────────────────────────────────────

    @Test
    void nothingDueMeansWaitThePollInterval() {
        assertThat(relay(new FakeBroker(), 100, 30).pollOnce()).isEqualTo(Duration.ofMillis(50));
    }

    @Test
    void aBatchThatIsNotFullIsPublishedThenThePollIntervalIsWaited() {
        var broker = new FakeBroker();
        List<UUID> ids = write(3, VIDEO_EVENTS);
        assertThat(relay(broker, 100, 30).pollOnce()).isEqualTo(Duration.ofMillis(50));
        assertThat(broker.received).containsExactlyInAnyOrderElementsOf(ids);
        assertThat(count("published_at IS NOT NULL")).isEqualTo(3);
    }

    @Test
    void aFullBatchMeansPollAgainAtOnce() {                                                   // catch-up
        write(5, VIDEO_EVENTS);
        assertThat(relay(new FakeBroker(), 2, 30).pollOnce()).isEqualTo(Duration.ZERO);
    }

    @Test
    void whenEveryRowIsRefusedTheRelayRestsForTheBackoffMax() {                               // Option B
        var broker = new FakeBroker();
        broker.down = true;
        write(5, VIDEO_EVENTS);
        // Even though the batch is full, everything failed: wait retry-backoff-max, don't poll at once.
        assertThat(relay(broker, 5, 30).pollOnce()).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void oneBadRowBacksOffWhileTheOthersArePublished() {                                      // AC-7, relay half
        var broker = new FakeBroker();
        List<UUID> good = write(9, VIDEO_EVENTS);
        UUID bad = write(1, MISSING).getFirst();

        var relay = relay(broker, 100, 30);
        assertThat(relay.pollOnce()).isEqualTo(Duration.ofMillis(50));   // some were accepted: no Option B pause
        assertThat(broker.received).containsExactlyInAnyOrderElementsOf(good);
        assertThat(count("published_at IS NOT NULL")).isEqualTo(9);
        var row = jdbc.queryForMap("SELECT attempts, last_error, published_at FROM outbox WHERE id = ?", bad);
        assertThat(row).containsEntry("attempts", 1).containsEntry("published_at", null)
                .containsEntry("last_error", "NotFound: Topic does not exist");
    }

    @Test
    void aRowThatKeepsFailingWaitsLongerEachTime() throws Exception {
        UUID bad = write(1, MISSING).getFirst();
        var relay = relay(new FakeBroker(), 100, 30);
        // 50 ms, 100 ms, 200 ms, 400 ms (poll interval doubling; the cap here is 1 s).
        long[] expectedMillis = {50, 100, 200, 400};
        for (long expected : expectedMillis) {
            await("the row is due", Duration.ofSeconds(3), () -> count("next_attempt_at <= now()") == 1);
            // The mark sets next_attempt_at = its now() + wait, and its now() lies between these two clock reads,
            // so the check holds however slow the machine is.
            var before = jdbc.queryForObject("SELECT clock_timestamp()", java.time.OffsetDateTime.class);
            relay.pollOnce();
            var after = jdbc.queryForObject("SELECT clock_timestamp()", java.time.OffsetDateTime.class);
            var next = jdbc.queryForObject("SELECT next_attempt_at FROM outbox WHERE id = ?",
                    java.time.OffsetDateTime.class, bad);
            assertThat(next).as("wait %d ms", expected)
                    .isBetween(before.plus(Duration.ofMillis(expected)), after.plus(Duration.ofMillis(expected)));
        }
        assertThat(jdbc.queryForObject("SELECT attempts FROM outbox", Integer.class)).isEqualTo(4);
    }

    // ── Email rows (sub-problem 5b, §5.6) ────────────────────────────────────────────────────────────

    private static final String EMAIL = "email:password_changed";

    /** Seconds until the row's next try, on the database clock. */
    private static double waitOf(UUID id) {
        return jdbc.queryForObject("SELECT EXTRACT(EPOCH FROM next_attempt_at - now()) FROM outbox WHERE id = ?",
                Double.class, id);
    }

    /** "Moves the clock": the row's wait is over now. */
    private static void due(UUID id) {
        jdbc.update("UPDATE outbox SET next_attempt_at = now() WHERE id = ?", id);
    }

    @Test
    void aRefusedEmailWaitsOneFiveThirtyMinutesThenHourlyAndIsGivenUpAfter24Hours() {        // AC-12
        var ses = new FakeBroker();
        ses.down = true;                                                 // SES refuses
        UUID id = write(1, EMAIL).getFirst();
        var relay = relay(ses, 100, 30);

        double[] expectedMinutes = {1, 5, 30, 60, 60};
        for (double minutes : expectedMinutes) {
            relay.pollOnce();
            assertThat(waitOf(id)).isCloseTo(minutes * 60, org.assertj.core.data.Offset.offset(2.0));
            due(id);
        }
        assertThat(jdbc.queryForObject("SELECT attempts FROM outbox WHERE id = ?", Integer.class, id)).isEqualTo(5);
        assertThat(count("failed_at IS NOT NULL")).isZero();

        // 24 hours later (the row was written a day ago), SES still refuses: the row is given up.
        jdbc.update("UPDATE outbox SET occurred_at = now() - interval '24 hours' WHERE id = ?", id);
        relay.pollOnce();
        var row = jdbc.queryForMap("SELECT failed_at, published_at, attempts FROM outbox WHERE id = ?", id);
        assertThat(row.get("failed_at")).isNotNull();
        assertThat(row).containsEntry("published_at", null).containsEntry("attempts", 6);

        // It is no longer polled, even when "due" and even when SES is back.
        ses.down = false;
        due(id);
        int calls = ses.calls.get();
        relay.pollOnce();
        assertThat(ses.calls.get()).isEqualTo(calls);
        assertThat(ses.received).doesNotContain(id);
    }

    @Test
    void anEmailThatSucceedsBeforeTheGiveUpIsPublished() {
        var ses = new FakeBroker();
        ses.down = true;
        UUID id = write(1, EMAIL).getFirst();
        var relay = relay(ses, 100, 30);
        relay.pollOnce();
        jdbc.update("UPDATE outbox SET occurred_at = now() - interval '23 hours', next_attempt_at = now() WHERE id = ?",
                id);
        ses.down = false;                                                // SES is back within the 24 hours
        relay.pollOnce();
        var row = jdbc.queryForMap("SELECT failed_at, published_at FROM outbox WHERE id = ?", id);
        assertThat(row.get("published_at")).isNotNull();
        assertThat(row).containsEntry("failed_at", null);
    }

    @Test
    void eventRowsAreNeverGivenUpHoweverOldTheyAre() {
        var broker = new FakeBroker();
        broker.down = true;
        UUID id = write(1, VIDEO_EVENTS).getFirst();
        jdbc.update("UPDATE outbox SET occurred_at = now() - interval '30 days' WHERE id = ?", id);
        relay(broker, 100, 30).pollOnce();
        var row = jdbc.queryForMap("SELECT failed_at, attempts FROM outbox WHERE id = ?", id);
        assertThat(row).containsEntry("failed_at", null).containsEntry("attempts", 1);
        assertThat(waitOf(id)).isLessThan(1.0);                          // the event backoff, not the email plan
    }

    // ── The loop ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    void whileTheBrokerIsDownWritesWorkAndEventsWaitThenAllArrive() throws Exception {      // AC-4, relay half
        var broker = new FakeBroker();
        broker.down = true;
        relay(broker, 100, 30).start();

        List<UUID> ids = write(10, VIDEO_EVENTS);                       // business writes keep working
        await("the relay tried", Duration.ofSeconds(3), () -> count("attempts > 0") == 10);
        assertThat(count("published_at IS NULL")).isEqualTo(10);
        assertThat(broker.received).isEmpty();

        broker.down = false;                                            // the broker is back
        await("all 10 published", Duration.ofSeconds(5), () -> count("published_at IS NOT NULL") == 10);
        assertThat(broker.received).containsExactlyInAnyOrderElementsOf(ids);
    }

    @Test
    void whileTheBrokerIsDownTheRelayDoesNotHammerIt() throws Exception {                   // Option B
        var broker = new FakeBroker();
        broker.down = true;
        write(3, VIDEO_EVENTS);
        relay(broker, 100, 30).start();
        Thread.sleep(1_500);
        // Without the pause: about 5 tries in 1.5 s (rows due at 0, 50, 150, 350, 750 ms ...); with it: 2.
        assertThat(broker.calls.get()).isBetween(1, 2);
    }

    @Test
    void aBacklogIsCaughtUpInFullBatchesWithoutWaiting() throws Exception {
        var broker = new FakeBroker();
        write(1_000, VIDEO_EVENTS);
        long start = System.nanoTime();
        relay(broker, 100, 30).start();
        await("1,000 published", Duration.ofSeconds(10), () -> count("published_at IS NOT NULL") == 1_000);
        // 10 full batches back to back: far less than 10 poll intervals plus work would allow if it waited.
        assertThat(broker.calls.get()).isEqualTo(10);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
    }

    @Test
    void threeRelaysOnOneThousandRowsPublishEachRowOnce() throws Exception {                 // AC-5
        write(1_000, VIDEO_EVENTS);
        List<FakeBroker> brokers = List.of(new FakeBroker(), new FakeBroker(), new FakeBroker());
        brokers.forEach(broker -> relay(broker, 50, 30).start());

        await("1,000 published", Duration.ofSeconds(15), () -> count("published_at IS NOT NULL") == 1_000);
        List<UUID> sent = brokers.stream().flatMap(broker -> broker.received.stream()).toList();
        assertThat(sent).hasSize(1_000).doesNotHaveDuplicates();
        assertThat(brokers).allMatch(broker -> !broker.received.isEmpty());   // all three did work
    }

    @Test
    void aRelayThatCrashedAfterSendingIsRepeatedOnlyAfterTheLease() throws Exception {      // AC-6, relay half
        UUID id = write(1, VIDEO_EVENTS).getFirst();
        // Pod A: claims with a 1 s lease, sends, then "crashes" before marking.
        var crashed = new FakeBroker();
        crashed.send(store.claim(100, Duration.ofSeconds(1)));
        long sentAt = crashed.receivedAtNanos.get(id);

        // Pod B keeps polling; it may send the same eventId again, but not before the lease ran out.
        var other = new FakeBroker();
        relay(other, 100, 30).start();
        await("sent again", Duration.ofSeconds(5), () -> other.received.contains(id));
        assertThat(Duration.ofNanos(other.receivedAtNanos.get(id) - sentAt)).isGreaterThanOrEqualTo(
                Duration.ofMillis(900));
        await("marked", Duration.ofSeconds(2), () -> count("published_at IS NOT NULL") == 1);
    }

    @Test
    void onShutdownTheRunningBatchIsFinishedAndNoNewOneIsTaken() throws Exception {
        var broker = new FakeBroker();
        broker.inSend = new CountDownLatch(1);
        broker.gate = new CountDownLatch(1);                            // the send "takes long"
        UUID first = write(1, VIDEO_EVENTS).getFirst();
        var relay = relay(broker, 100, 30);
        relay.start();
        assertThat(broker.inSend.await(5, TimeUnit.SECONDS)).isTrue();

        var stopped = new CountDownLatch(1);
        relay.stop(stopped::countDown);                                 // SIGTERM while the batch is being sent
        assertThat(stopped.await(200, TimeUnit.MILLISECONDS)).as("waits for the running batch").isFalse();
        broker.gate.countDown();
        assertThat(stopped.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(relay.isRunning()).isFalse();
        assertThat(jdbc.queryForObject("SELECT published_at IS NOT NULL FROM outbox WHERE id = ?", Boolean.class,
                first)).as("the running batch was marked").isTrue();

        write(1, VIDEO_EVENTS);
        Thread.sleep(300);
        assertThat(broker.calls.get()).as("no new batch after stop").isEqualTo(1);
    }

    @Test
    void aDatabaseErrorDoesNotStopTheRelay() throws Exception {
        var failingOnce = new OutboxStore(named, transactions) {
            final AtomicInteger claims = new AtomicInteger();

            @Override
            List<OutboxRow> claim(int batchSize, Duration lease) {
                if (claims.incrementAndGet() == 1) {
                    throw new DataAccessResourceFailureException("Connection refused");
                }
                return super.claim(batchSize, lease);
            }
        };
        var broker = new FakeBroker();
        var relay = new OutboxRelay(failingOnce, broker, settings(100, 30), METRICS);
        relays.add(relay);
        UUID id = write(1, VIDEO_EVENTS).getFirst();
        relay.start();
        await("published after the database came back", Duration.ofSeconds(3), () -> broker.received.contains(id));
        assertThat(failingOnce.claims.get()).isGreaterThan(1);
    }
}
