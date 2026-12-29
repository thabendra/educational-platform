package com.sparta.account.feedback;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.account.feedback.FeedbackStore.NewFeedback;
import com.sparta.account.jwt.TestKeys;
import com.sparta.platform.core.id.Ids;

/** ACC-19's feedback table (V11) and FeedbackStore on a real PostgreSQL: the checks, the indexes, insert or repeat. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
class FeedbackStoreTest {

    static final String TITLE = "Upload stops";
    static final String DESCRIPTION = "The upload stops at 90 percent every time.";

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @DynamicPropertySource
    static void signingKeys(DynamicPropertyRegistry registry) {
        registry.add("sparta.account.jwt.key-set-file", TestKeys::keySetFile);
    }

    @Autowired
    JdbcTemplate sql;

    @Autowired
    FeedbackStore store;

    @Autowired
    PlatformTransactionManager transactions;

    UUID mia;

    @BeforeEach
    void aCustomer() {
        sql.update("DELETE FROM feedback");
        sql.update("DELETE FROM users");
        mia = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name) "
                + "VALUES (?, 'CUSTOMER', 'ACTIVE', 'mia@example.test', 'mia_lee', 'Mia', 'Lee')", mia);
    }

    // ── insert or repeat ─────────────────────────────────────────────────────────────────────────────

    @Test
    void anInsertStoresANewItemWithTheCustomerAndTheTime() {
        UUID key = Ids.newId();
        UUID id = Ids.newId();

        Optional<UUID> stored = inTransaction(() -> store.insert(id, problem(key)));

        assertThat(stored).contains(id);
        Map<String, Object> row = sql.queryForMap("SELECT * FROM feedback WHERE id = ?", id);
        assertThat(row).containsEntry("customer_id", mia).containsEntry("client_request_id", key)
                .containsEntry("type", "PROBLEM").containsEntry("category", "UPLOAD").containsEntry("severity", "HIGH")
                .containsEntry("priority", null).containsEntry("title", TITLE).containsEntry("description", DESCRIPTION)
                .containsEntry("rating", null).containsEntry("status", "NEW").containsEntry("reviewed_at", null)
                .containsEntry("version", 0L);
        assertThat(row.get("created_at")).isNotNull();
    }

    @Test
    void theSameKeyAgainStoresNothingAndFindGivesTheFirstItem() {
        UUID key = Ids.newId();
        UUID first = Ids.newId();
        inTransaction(() -> store.insert(first, problem(key)));

        Optional<UUID> again = inTransaction(() -> store.insert(Ids.newId(), improvement(key)));

        assertThat(again).isEmpty();
        assertThat(store.find(mia, key)).contains(first);
        assertThat(sql.queryForObject("SELECT count(*) FROM feedback", Long.class)).isEqualTo(1);
        assertThat(store.find(mia, Ids.newId())).isEmpty();
    }

    @Test
    void theKeyIsPerCustomer() {
        UUID tom = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name) "
                + "VALUES (?, 'CUSTOMER', 'ACTIVE', 'tom@example.test', 'tom_kay', 'Tom', 'Kay')", tom);
        UUID key = Ids.newId();
        inTransaction(() -> store.insert(Ids.newId(), problem(key)));

        Optional<UUID> toms = inTransaction(() -> store.insert(Ids.newId(), new NewFeedback(tom, key, "PROBLEM",
                "UPLOAD", "LOW", null, TITLE, DESCRIPTION, 3)));

        assertThat(toms).isPresent();
    }

    // ── the count of the last 24 hours ───────────────────────────────────────────────────────────────

    @Test
    void theCountIsTheLast24HoursButTheGivenItem() {
        for (int i = 0; i < 3; i++) {
            inTransaction(() -> store.insert(Ids.newId(), problem(Ids.newId())));
        }
        UUID old = Ids.newId();
        inTransaction(() -> store.insert(old, problem(Ids.newId())));
        sql.update("UPDATE feedback SET created_at = now() - interval '24 hours 1 second', version = version + 1 "
                + "WHERE id = ?", old);
        UUID latest = Ids.newId();
        inTransaction(() -> store.insert(latest, problem(Ids.newId())));

        assertThat(inTransaction(() -> store.countLastDay(mia, latest))).isEqualTo(3);
        assertThat(inTransaction(() -> store.countLastDay(mia, Ids.newId()))).isEqualTo(4);
        assertThat(inTransaction(() -> store.countLastDay(Ids.newId(), latest))).isZero();
    }

    @Test
    void theLockMakesASecondTransactionOfTheSameCustomerWait() throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> first = CompletableFuture.runAsync(() -> inTransaction(() -> {
            store.lockCustomer(mia);
            locked.countDown();
            await(release);
            return null;
        }));
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();

        CompletableFuture<Long> second = CompletableFuture.supplyAsync(() -> inTransaction(() -> {
            long start = System.nanoTime();
            store.lockCustomer(mia);
            return System.nanoTime() - start;
        }));
        Thread.sleep(300);
        assertThat(second).isNotDone();   // waits for the first
        CompletableFuture<Void> other = CompletableFuture.runAsync(() -> inTransaction(() -> {
            store.lockCustomer(Ids.newId());   // another customer does not wait
            return null;
        }));
        other.get(5, TimeUnit.SECONDS);
        release.countDown();

        first.get(10, TimeUnit.SECONDS);
        assertThat(TimeUnit.NANOSECONDS.toMillis(second.get(10, TimeUnit.SECONDS))).isGreaterThanOrEqualTo(250);
    }

    @Test
    void theWritesRunOnlyInTheCallersTransaction() {
        assertThatThrownBy(() -> store.lockCustomer(mia)).isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> store.insert(Ids.newId(), problem(Ids.newId())))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> store.countLastDay(mia, Ids.newId()))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    // ── the table's checks ───────────────────────────────────────────────────────────────────────────

    @Test
    void theChecksRefuseAWrongTypeTheOtherTypesFieldARatingOrALength() {
        List<NewFeedback> wrong = List.of(
                new NewFeedback(mia, Ids.newId(), "QUESTION", "OTHER", "LOW", null, TITLE, DESCRIPTION, null),
                new NewFeedback(mia, Ids.newId(), "PROBLEM", "UPLOAD", null, null, TITLE, DESCRIPTION, null),
                new NewFeedback(mia, Ids.newId(), "PROBLEM", "UPLOAD", "LOW", "IMPORTANT", TITLE, DESCRIPTION, null),
                new NewFeedback(mia, Ids.newId(), "IMPROVEMENT", "SOCIAL", null, null, TITLE, DESCRIPTION, null),
                new NewFeedback(mia, Ids.newId(), "IMPROVEMENT", "SOCIAL", "LOW", "IMPORTANT", TITLE, DESCRIPTION,
                        null),
                new NewFeedback(mia, Ids.newId(), "PROBLEM", "UPLOAD", "LOW", null, TITLE, DESCRIPTION, 0),
                new NewFeedback(mia, Ids.newId(), "PROBLEM", "UPLOAD", "LOW", null, TITLE, DESCRIPTION, 6),
                new NewFeedback(mia, Ids.newId(), "PROBLEM", "UPLOAD", "LOW", null, "Slow", DESCRIPTION, null),
                new NewFeedback(mia, Ids.newId(), "PROBLEM", "UPLOAD", "LOW", null, TITLE, "Too short text.", null));
        for (NewFeedback item : wrong) {
            assertThatThrownBy(() -> inTransaction(() -> store.insert(Ids.newId(), item))).as(item.toString())
                    .isInstanceOf(DataIntegrityViolationException.class);
        }
        assertThatThrownBy(() -> sql.update("UPDATE feedback SET status = 'DONE', version = version + 1"
                + " WHERE id = ?", insertOne())).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(sql.queryForObject("SELECT count(*) FROM feedback", Long.class)).isEqualTo(1);
    }

    @Test
    void aMultiLineDescriptionOfTheMaximumLengthAndTheEdgesAreKept() {
        String description = ("line one\nline two\n" + "x".repeat(2000)).substring(0, 2000);
        UUID id = Ids.newId();

        inTransaction(() -> store.insert(id, new NewFeedback(mia, Ids.newId(), "IMPROVEMENT", "SOCIAL", null,
                "ESSENTIAL", "x".repeat(100), description, 5)));

        assertThat(sql.queryForObject("SELECT description FROM feedback WHERE id = ?", String.class, id))
                .isEqualTo(description).contains("\n");
    }

    @Test
    void theCustomerMustBeAnAccount() {
        assertThatThrownBy(() -> inTransaction(() -> store.insert(Ids.newId(), new NewFeedback(Ids.newId(),
                Ids.newId(), "PROBLEM", "UPLOAD", "LOW", null, TITLE, DESCRIPTION, null))))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void anUpdateMustRaiseTheVersionAndSetsUpdatedAt() {
        UUID id = insertOne();

        assertThatThrownBy(() -> sql.update("UPDATE feedback SET status = 'REVIEWED' WHERE id = ?", id))
                .hasMessageContaining("version");
        sql.update("UPDATE feedback SET status = 'REVIEWED', reviewed_at = now(), version = version + 1 WHERE id = ?",
                id);
        assertThat(sql.queryForObject("SELECT updated_at >= created_at FROM feedback WHERE id = ?", Boolean.class, id))
                .isTrue();
    }

    @Test
    void theIndexesAndColumnSizesAreTheSpecs() {
        List<String> indexes = sql.queryForList("SELECT indexdef FROM pg_indexes WHERE tablename = 'feedback' "
                + "ORDER BY indexname", String.class);

        assertThat(indexes).anySatisfy(i -> assertThat(i).contains("feedback_customer_created_idx")
                .contains("(customer_id, created_at)"));
        assertThat(indexes).anySatisfy(i -> assertThat(i).contains("feedback_status_created_idx")
                .contains("(status, created_at)"));
        assertThat(indexes).anySatisfy(i -> assertThat(i).contains("feedback_new_idx").contains("(created_at)")
                .contains("WHERE ((status)::text = 'NEW'::text)"));
        assertThat(indexes).anySatisfy(i -> assertThat(i).contains("feedback_customer_request_uk")
                .contains("(customer_id, client_request_id)"));
        assertThat(sql.queryForList("SELECT column_name || ':' || character_maximum_length FROM "
                + "information_schema.columns WHERE table_name = 'feedback' AND character_maximum_length IS NOT NULL "
                + "ORDER BY column_name", String.class)).containsExactly("category:32", "description:2000",
                "priority:16", "severity:16", "status:16", "title:100", "type:16");
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────

    private UUID insertOne() {
        UUID id = Ids.newId();
        inTransaction(() -> store.insert(id, problem(Ids.newId())));
        return id;
    }

    private NewFeedback problem(UUID key) {
        return new NewFeedback(mia, key, "PROBLEM", "UPLOAD", "HIGH", null, TITLE, DESCRIPTION, null);
    }

    private NewFeedback improvement(UUID key) {
        return new NewFeedback(mia, key, "IMPROVEMENT", "SOCIAL", null, "IMPORTANT", TITLE, DESCRIPTION, 4);
    }

    private <T> T inTransaction(java.util.function.Supplier<T> work) {
        return new TransactionTemplate(transactions).execute(tx -> work.get());
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
