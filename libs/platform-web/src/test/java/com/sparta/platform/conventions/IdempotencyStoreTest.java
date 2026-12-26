package com.sparta.platform.conventions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.platform.conventions.IdempotencyStore.StoredReply;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.jobs.PurgeRegistration;
import com.sparta.platform.jobs.PurgeRunner;
import com.sparta.platform.jobs.testing.PurgeChecks;

/**
 * The idempotency_record store on a real PostgreSQL migrated like a service with platform-web (db/web): the steps of
 * CON-04's main flow, two requests with the same key at once, and the daily purge.
 */
@Testcontainers
class IdempotencyStoreTest {

    static final String SCOPE = "video.startUpload";
    static final String OWNER = "0193ab00-0000-7000-8000-000000000042";
    static final String HASH_A = "a".repeat(64);
    static final String HASH_B = "b".repeat(64);
    static final String REPLY = "{\"uploadId\": \"U1\"}";

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("video").withUsername("video").withPassword("test-only-password");

    static JdbcTemplate jdbc;
    static IdempotencyStore store;
    static TransactionTemplate tx;
    static PurgeRunner purges;

    @BeforeAll
    static void migrate() {
        Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
                .locations("classpath:db/web").load().migrate();
        var dataSource = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        store = new IdempotencyStore(new NamedParameterJdbcTemplate(dataSource));
        var transactions = new DataSourceTransactionManager(dataSource);
        tx = new TransactionTemplate(transactions);
        purges = new PurgeRunner(jdbc, transactions, 1_000, Duration.ZERO, Duration.ofMinutes(60),
                Duration.ofSeconds(60));
    }

    @BeforeEach
    void empty() {
        jdbc.execute("TRUNCATE idempotency_record");
    }

    static IdempotencyRecord record(UUID key, String hash) {
        return new IdempotencyRecord(SCOPE, OWNER, key, hash);
    }

    /** One whole request in its own transaction: claim, then (if new) the work and complete. */
    static Optional<StoredReply> request(IdempotencyRecord record, int status, String body) {
        return tx.execute(s -> {
            Optional<StoredReply> earlier = store.claim(record);
            if (earlier.isEmpty()) {
                store.complete(record, status, body);
            }
            return earlier;
        });
    }

    static void assertError(Runnable call, ErrorCode code) {
        assertThatThrownBy(call::run)
                .isInstanceOfSatisfying(SpartaException.class, e -> assertThat(e.code()).isEqualTo(code));
    }

    static long rows() {
        return jdbc.queryForObject("SELECT count(*) FROM idempotency_record", Long.class);
    }

    @Test
    void theFirstRequestRunsAndItsReplyIsStored() {
        UUID key = UUID.randomUUID();

        assertThat(request(record(key, HASH_A), 201, REPLY)).isEmpty();

        var row = jdbc.queryForMap("SELECT status, reply_status, request_hash FROM idempotency_record");
        assertThat(row).containsEntry("status", "DONE").containsEntry("reply_status", 201)
                .containsEntry("request_hash", HASH_A);
    }

    @Test
    void theSameRequestAgainGetsTheStoredReplyAndNothingRuns() {   // AC-1 (the store's part)
        UUID key = UUID.randomUUID();
        request(record(key, HASH_A), 201, REPLY);

        Optional<StoredReply> again = request(record(key, HASH_A), 500, "{\"never\": true}");

        assertThat(again).hasValueSatisfying(reply -> {
            assertThat(reply.status()).isEqualTo(201);
            assertThat(reply.body()).isEqualToIgnoringWhitespace(REPLY);
        });
        assertThat(rows()).isEqualTo(1);
    }

    @Test
    void aReplyWithNoBodyIsReplayedWithNoBody() {
        UUID key = UUID.randomUUID();
        request(record(key, HASH_A), 204, null);

        assertThat(request(record(key, HASH_A), 204, null))
                .hasValueSatisfying(reply -> assertThat(reply.body()).isNull());
    }

    @Test
    void theSameKeyWithOtherDetailsIsKeyReused() {   // AC-2 (the store's part)
        UUID key = UUID.randomUUID();
        request(record(key, HASH_A), 201, REPLY);

        assertError(() -> request(record(key, HASH_B), 201, REPLY), ErrorCode.IDEMPOTENCY_KEY_REUSED);
    }

    @Test
    void theKeyBelongsToTheOperationAndTheOwner() {
        UUID key = UUID.randomUUID();
        request(record(key, HASH_A), 201, REPLY);

        assertThat(request(new IdempotencyRecord("video.other", OWNER, key, HASH_B), 201, REPLY)).isEmpty();
        assertThat(request(new IdempotencyRecord(SCOPE, "another-user", key, HASH_B), 201, REPLY)).isEmpty();
        assertThat(rows()).isEqualTo(3);
    }

    @Test
    void aRolledBackRequestLeavesNoRecordSoTheRetryRunsAgain() {   // AC-5 (the store's part)
        UUID key = UUID.randomUUID();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            store.claim(record(key, HASH_A));
            throw new IllegalStateException("unexpected");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(rows()).isZero();
        assertThat(request(record(key, HASH_A), 201, REPLY)).isEmpty();
    }

    @Test
    void aRecordLeftInProgressIsRequestInProgress() {
        // Normally impossible (the record commits only as DONE); a row written by hand stands in for it.
        UUID key = UUID.randomUUID();
        jdbc.update("INSERT INTO idempotency_record (scope, owner, idem_key, request_hash, status)"
                + " VALUES (?, ?, ?, ?, 'IN_PROGRESS')", SCOPE, OWNER, key, HASH_A);

        assertError(() -> request(record(key, HASH_A), 201, REPLY), ErrorCode.REQUEST_IN_PROGRESS);
    }

    @Test
    void theSecondOfTwoRequestsAtOnceWaitsAndGetsTheFirstsReply() throws Exception {   // alternative flow
        UUID key = UUID.randomUUID();
        var firstClaimed = new CountDownLatch(1);
        var letFirstFinish = new CountDownLatch(1);

        CompletableFuture<Void> first = CompletableFuture.runAsync(() -> tx.executeWithoutResult(s -> {
            assertThat(store.claim(record(key, HASH_A))).isEmpty();
            firstClaimed.countDown();
            await(letFirstFinish);
            store.complete(record(key, HASH_A), 201, REPLY);
        }));
        assertThat(firstClaimed.await(10, TimeUnit.SECONDS)).isTrue();
        CompletableFuture<Optional<StoredReply>> second =
                CompletableFuture.supplyAsync(() -> request(record(key, HASH_A), 500, "{}"));

        Thread.sleep(300);
        assertThat(second).isNotDone();   // waiting for the first one's row lock
        letFirstFinish.countDown();

        first.get(10, TimeUnit.SECONDS);
        assertThat(second.get(10, TimeUnit.SECONDS)).hasValueSatisfying(r -> assertThat(r.status()).isEqualTo(201));
    }

    @Test
    void whenTheFirstRollsBackTheWaitingSecondRuns() throws Exception {
        UUID key = UUID.randomUUID();
        var firstClaimed = new CountDownLatch(1);
        var letFirstFail = new CountDownLatch(1);

        CompletableFuture<Void> first = CompletableFuture.runAsync(() -> tx.executeWithoutResult(s -> {
            store.claim(record(key, HASH_A));
            firstClaimed.countDown();
            await(letFirstFail);
            s.setRollbackOnly();
        }));
        assertThat(firstClaimed.await(10, TimeUnit.SECONDS)).isTrue();
        CompletableFuture<Optional<StoredReply>> second =
                CompletableFuture.supplyAsync(() -> request(record(key, HASH_A), 201, REPLY));
        Thread.sleep(300);
        letFirstFail.countDown();

        first.get(10, TimeUnit.SECONDS);
        assertThat(second.get(10, TimeUnit.SECONDS)).isEmpty();
        assertThat(rows()).isEqualTo(1);
    }

    @Test
    void waitingLongerThanTheStatementTimeoutIsRequestInProgress() throws Exception {
        UUID key = UUID.randomUUID();
        var firstClaimed = new CountDownLatch(1);
        var letFirstFinish = new CountDownLatch(1);
        CompletableFuture<Void> first = CompletableFuture.runAsync(() -> tx.executeWithoutResult(s -> {
            store.claim(record(key, HASH_A));
            firstClaimed.countDown();
            await(letFirstFinish);
            store.complete(record(key, HASH_A), 201, REPLY);
        }));
        try {
            assertThat(firstClaimed.await(10, TimeUnit.SECONDS)).isTrue();

            // The service's statement_timeout is 5 s (shared.service.db-statement-timeout-ms); shorter here.
            assertError(() -> tx.executeWithoutResult(s -> {
                jdbc.execute("SET LOCAL statement_timeout = '300ms'");
                store.claim(record(key, HASH_A));
            }), ErrorCode.REQUEST_IN_PROGRESS);
        } finally {
            letFirstFinish.countDown();
            first.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void bothCallsRefuseToRunOutsideATransaction() {
        assertThatThrownBy(() -> store.claim(record(UUID.randomUUID(), HASH_A)))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> store.complete(record(UUID.randomUUID(), HASH_A), 201, REPLY))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void completingWithoutAClaimIsAProgrammingError() {
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> store.complete(record(UUID.randomUUID(), HASH_A),
                201, REPLY))).isInstanceOf(IllegalStateException.class).hasMessageContaining("claim it first");
    }

    @Test
    void aReplyOver16KbIsRefused() {
        UUID key = UUID.randomUUID();
        String big = "{\"x\": \"" + "y".repeat(IdempotencyStore.MAX_REPLY_BYTES) + "\"}";

        assertThatThrownBy(() -> request(record(key, HASH_A), 201, big))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("yyyy");
        assertThat(rows()).isZero();
    }

    @Test
    void aReplyStatusMustBeAnHttpStatus() {
        assertThatThrownBy(() -> request(record(UUID.randomUUID(), HASH_A), 42, REPLY))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theDailyPurgeHasAnIndexAndKeepsRecordsYoungerThan24Hours() {
        PurgeRegistration purge = IdempotencyPurgeAutoConfiguration.idempotencyPurge("video", Duration.ofHours(24));
        assertThat(purge.name()).isEqualTo("video.purge-idempotency");

        PurgeChecks.assertIndexed(jdbc, purge);
        PurgeChecks.assertNewerRowsStay(jdbc, purges, purge, age -> jdbc.update("""
                INSERT INTO idempotency_record (scope, owner, idem_key, request_hash, status, reply_status, created_at)
                VALUES (?, ?, gen_random_uuid(), ?, 'DONE', 201, now() - make_interval(secs => ?))""",
                SCOPE, OWNER, HASH_A, (double) age.toSeconds()));
    }

    @Test
    void theStatusCheckRefusesOtherValues() {
        assertThatThrownBy(() -> jdbc.update("INSERT INTO idempotency_record (scope, owner, idem_key, request_hash,"
                + " status) VALUES (?, ?, gen_random_uuid(), ?, 'FAILED')", SCOPE, OWNER, HASH_A))
                .hasMessageContaining("idempotency_record_status_ck");
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
