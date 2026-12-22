package com.sparta.platform.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.platform.jobs.testing.PurgeChecks;

/** The batched purge on a real PostgreSQL (PLT-07 AC-4, AC-6, AC-10, AC-11, AC-12 purge side). */
@Testcontainers
class PurgeRunnerTest {

    private static final Duration DAYS_90 = Duration.ofDays(90);
    private static final PurgeRegistration PURGE =
            PurgeJob.register("test.purge-test", "purge_test", "created_at", DAYS_90, "");

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("purge").withUsername("purge").withPassword("test-only-password");

    static JdbcTemplate jdbc;
    static DataSourceTransactionManager transactions;

    @BeforeAll
    static void createTables() {
        var dataSource = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        transactions = new DataSourceTransactionManager(dataSource);
        // The spec's test table: purge_test (id uuid, created_at timestamptz with an index).
        jdbc.execute("""
                CREATE TABLE purge_test (
                    id         uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
                    created_at timestamptz NOT NULL,
                    note       text);
                CREATE INDEX purge_test_created_at_idx ON purge_test (created_at);
                CREATE TABLE outbox_test (
                    id           uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
                    created_at   timestamptz NOT NULL,
                    published_at timestamptz);
                CREATE INDEX outbox_test_published_at_idx ON outbox_test (published_at);
                CREATE TABLE unindexed_test (
                    id         uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
                    owner_id   uuid        NOT NULL,
                    created_at timestamptz NOT NULL);
                CREATE INDEX unindexed_test_owner_id_created_at_idx ON unindexed_test (owner_id, created_at);
                CREATE FUNCTION purge_test_fail() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF OLD.note = 'fail' THEN RAISE EXCEPTION 'batch 3 failed'; END IF;
                    IF OLD.note = 'slow' THEN PERFORM pg_sleep(0.5); END IF;
                    RETURN OLD;
                END $$;
                CREATE TABLE skipped (id uuid PRIMARY KEY);
                -- A row its batch misses: 'skip-once' the first time only (as a row updated during the batch,
                -- which moved to a new ctid), 'never' every time (a row the purge can't delete now).
                CREATE FUNCTION purge_test_skip() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF OLD.note = 'never' THEN RETURN NULL; END IF;
                    IF OLD.note = 'skip-once' AND NOT EXISTS (SELECT 1 FROM skipped WHERE id = OLD.id) THEN
                        INSERT INTO skipped VALUES (OLD.id);
                        RETURN NULL;
                    END IF;
                    RETURN OLD;
                END $$;
                """);
    }

    @BeforeEach
    void empty() {
        jdbc.execute("TRUNCATE purge_test, outbox_test, skipped");
    }

    @AfterEach
    void dropTrigger() {
        jdbc.execute("DROP TRIGGER IF EXISTS purge_test_fail ON purge_test");
    }

    private static PurgeRunner runner() {
        return new PurgeRunner(jdbc, transactions, 1000, Duration.ofMillis(10), Duration.ofMinutes(60),
                Duration.ofSeconds(60));
    }

    /**
     * Inserts {@code count} rows older than 90 days, one second apart; the n-th oldest has note
     * {@code noteOfNthOldest} when n == {@code nth}.
     */
    private static void insertOld(int count, int nth, String note) {
        jdbc.update("""
                INSERT INTO purge_test (created_at, note)
                SELECT now() - interval '91 days' - g * interval '1 second', CASE WHEN g = ? THEN ? END
                  FROM generate_series(1, ?) g""", count - nth + 1, note, count);
    }

    private static void insertOld(int count) {
        insertOld(count, 0, null);
    }

    private static void insertNew(int count) {
        jdbc.update("""
                INSERT INTO purge_test (created_at)
                SELECT now() - interval '89 days' + g * interval '1 second' FROM generate_series(1, ?) g""", count);
    }

    private static long count(String where) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM purge_test WHERE " + where, Long.class);
        return n == null ? 0 : n;
    }

    @Test
    void threeBatchesDelete2500OldRowsAndThe100NewerRowsStay() {                      // AC-4
        insertOld(2_500);
        insertNew(100);
        Recording context = new Recording();

        long deleted = runner().run(PURGE, context);

        assertThat(deleted).isEqualTo(2_500);
        assertThat(context.batches).containsExactly(1_000L, 1_000L, 500L);
        assertThat(count("true")).isEqualTo(100);
        assertThat(count("created_at < now() - interval '90 days'")).isZero();
    }

    @Test
    void aRowMissedByItsBatchDoesNotEndTheRunEarly() {
        insertOld(1_500, 10, "skip-once");                  // the 10th oldest row is in batch 1, and is missed
        insertNew(100);
        jdbc.execute("CREATE TRIGGER purge_test_fail BEFORE DELETE ON purge_test "
                + "FOR EACH ROW EXECUTE FUNCTION purge_test_skip()");
        Recording context = new Recording();

        long deleted = runner().run(PURGE, context);

        // 999 is short, but old rows are left: the next batch takes the missed row with the last 500.
        assertThat(context.batches).containsExactly(999L, 501L);
        assertThat(deleted).isEqualTo(1_500);
        assertThat(count("created_at < now() - interval '90 days'")).isZero();
        assertThat(count("true")).isEqualTo(100);
    }

    @Test
    void aBatchThatDeletesNothingEndsTheRunEvenWithOldRowsLeft() {
        insertOld(5, 1, "never");                           // can't be deleted now: no busy loop until maxRun
        jdbc.execute("CREATE TRIGGER purge_test_fail BEFORE DELETE ON purge_test "
                + "FOR EACH ROW EXECUTE FUNCTION purge_test_skip()");
        Recording context = new Recording();

        assertThat(runner().run(PURGE, context)).isEqualTo(4);

        assertThat(context.batches).containsExactly(4L, 0L);
        assertThat(count("true")).isEqualTo(1);
    }

    @Test
    void aFailureInBatch3KeepsBatches1And2DeletedAndTheNextRunFinishes() {             // AC-6
        insertOld(2_500, 2_001, "fail");                    // the 2,001st oldest row is in batch 3
        insertNew(100);
        jdbc.execute("CREATE TRIGGER purge_test_fail BEFORE DELETE ON purge_test "
                + "FOR EACH ROW EXECUTE FUNCTION purge_test_fail()");
        Recording first = new Recording();

        assertThatThrownBy(() -> runner().run(PURGE, first))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("batch 3 failed");
        assertThat(first.batches).containsExactly(1_000L, 1_000L);
        assertThat(count("created_at < now() - interval '90 days'")).as("batch 3 rolled back").isEqualTo(500);

        jdbc.execute("DROP TRIGGER purge_test_fail ON purge_test");
        Recording again = new Recording();
        assertThat(runner().run(PURGE, again)).isEqualTo(500);
        assertThat(again.batches).containsExactly(500L);
        assertThat(count("true")).isEqualTo(100);
    }

    @Test
    void theOutboxPurgeNeverDeletesUnpublishedRowsWhateverTheirAge() {               // AC-10
        jdbc.update("""
                INSERT INTO outbox_test (created_at, published_at)
                SELECT now() - interval '400 days', CASE WHEN g % 2 = 0 THEN now() - interval '399 days' END
                  FROM generate_series(1, 1500) g""");
        PurgeRegistration outbox = PurgeJob.register("test.purge-outbox", "outbox_test", "published_at",
                Duration.ofDays(7), "published_at IS NOT NULL");

        long deleted = runner().run(outbox, new Recording());

        assertThat(deleted).isEqualTo(750);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_test WHERE published_at IS NULL", Long.class))
                .isEqualTo(750);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_test WHERE published_at IS NOT NULL",
                Long.class)).isZero();
    }

    @Test
    void whenToldToStopItEndsAfterTheBatchThatIsCommitted() {                          // AC-12, purge side
        insertOld(2_500);
        Recording context = new Recording(batches -> !batches.isEmpty());       // stop requested during batch 1

        long deleted = runner().run(PURGE, context);

        assertThat(deleted).isEqualTo(1_000);
        assertThat(count("true")).as("batch 1 committed, the rest waits").isEqualTo(1_500);
    }

    @Test
    void afterTheTimeLimitTheRestWaitsForTheNextRun() {
        insertOld(2_500);
        PurgeRunner shortRun = new PurgeRunner(jdbc, transactions, 1000, Duration.ZERO, Duration.ofNanos(1),
                Duration.ofSeconds(60));

        assertThat(shortRun.run(PURGE, new Recording())).isEqualTo(1_000);
        assertThat(count("true")).isEqualTo(1_500);
    }

    @Test
    void withNothingToDeleteOneEmptyBatchEndsTheRun() {
        insertNew(10);
        Recording context = new Recording();

        assertThat(runner().run(PURGE, context)).isZero();

        assertThat(context.batches).containsExactly(0L);
        assertThat(count("true")).isEqualTo(10);
    }

    @Test
    void eachBatchRunsWithTheJobStatementTimeout() {
        insertOld(3, 1, "slow");                           // deleting it takes 0.5 s
        jdbc.execute("CREATE TRIGGER purge_test_fail BEFORE DELETE ON purge_test "
                + "FOR EACH ROW EXECUTE FUNCTION purge_test_fail()");
        PurgeRunner strict = new PurgeRunner(jdbc, transactions, 1000, Duration.ZERO, Duration.ofMinutes(1),
                Duration.ofMillis(100));

        assertThatThrownBy(() -> strict.run(PURGE, new Recording()))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("statement timeout");
        assertThat(count("true")).as("the batch rolled back").isEqualTo(3);
    }

    @Test
    void theIndexCheckFailsForATimeColumnWithoutItsOwnIndex() {                         // AC-11
        PurgeChecks.assertIndexed(jdbc, PURGE);
        PurgeChecks.assertIndexed(jdbc, PurgeJob.register("test.purge-outbox", "outbox_test", "published_at",
                DAYS_90, "published_at IS NOT NULL"));

        // created_at is only the second column of an index: PostgreSQL can't jump to old rows with it.
        PurgeRegistration unindexed = PurgeJob.register("test.purge-unindexed", "unindexed_test", "created_at",
                DAYS_90, "");
        assertThatThrownBy(() -> PurgeChecks.assertIndexed(jdbc, unindexed))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("unindexed_test has no index that starts with created_at");
    }

    @Test
    void theNewerRowsCheckPassesForACorrectPurge() {
        PurgeChecks.assertNewerRowsStay(jdbc, runner(), PURGE,
                age -> jdbc.update("INSERT INTO purge_test (created_at) VALUES (now() - make_interval(secs => ?))",
                        (double) age.toSeconds()));

        assertThat(count("true")).isEqualTo(1);
    }

    @Test
    void theNewerRowsCheckFailsWhenNothingOldIsDeleted() {
        PurgeRegistration keepsAll = PurgeJob.register("test.purge-test", "purge_test", "created_at", DAYS_90,
                "false");

        assertThatThrownBy(() -> PurgeChecks.assertNewerRowsStay(jdbc, runner(), keepsAll,
                age -> jdbc.update("INSERT INTO purge_test (created_at) VALUES (now() - make_interval(secs => ?))",
                        (double) age.toSeconds())))
                .isInstanceOf(AssertionError.class).hasMessageContaining("deleted nothing");
    }

    @Test
    void refusesBadSettings() {
        assertThatThrownBy(() -> new PurgeRunner(jdbc, transactions, 0, Duration.ZERO, Duration.ofMinutes(1),
                Duration.ofSeconds(1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PurgeRunner(jdbc, transactions, 10, Duration.ZERO, Duration.ZERO,
                Duration.ofSeconds(1))).isInstanceOf(IllegalArgumentException.class);
    }

    /** Records each batch's row count; asks to stop when {@code stopWhen} says so. */
    private static final class Recording implements JobContext {
        final List<Long> batches = new CopyOnWriteArrayList<>();
        private final Predicate<List<Long>> stopWhen;

        Recording() {
            this(batches -> false);
        }

        Recording(Predicate<List<Long>> stopWhen) {
            this.stopWhen = stopWhen;
        }

        @Override
        public String jobName() {
            return "test.purge-test";
        }

        @Override
        public boolean shouldStop() {
            return stopWhen.test(batches);
        }

        @Override
        public void reportProgress(long rows) {
            batches.add(rows);
        }
    }
}
