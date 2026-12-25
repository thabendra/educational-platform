package com.sparta.platform.copy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.flywaydb.core.Flyway;
import org.slf4j.LoggerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.contracts.account.v1.AccountStatus;
import com.sparta.contracts.account.v1.AccountSyncItem;
import com.sparta.contracts.common.v1.Role;
import com.sparta.platform.jobs.JobLock;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * The resync job (PLT-06 AC-7 to AC-10) on a real PostgreSQL, against the owner as an in-process gRPC server built
 * from the real account.proto (A-30): {@link AccountSyncStub}.
 */
@Testcontainers
class ResyncJobTest {

    private static final CopyTable TEST_COPY = CopyTable.builder("test_copy").key("id")
            .group("name", "name_version", "name", "status")
            .group("score", "score_version", "score")
            .statusColumn("status")
            .build();
    private static final Instant NOW = Instant.parse("2026-12-25T12:00:00Z");
    private static final String WEEKLY = "0 0 3 * * SUN";

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("resync").withUsername("resync_migrator").withPassword("test-only-password");

    static JdbcTemplate jdbc;
    static DataSourceTransactionManager transactions;

    AccountSyncStub owner;
    SimpleMeterRegistry registry;
    Copies copies;

    @BeforeAll
    static void migrate() {
        var result = Flyway.configure()
                .dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
                .locations("classpath:db/copy", "classpath:db/jobs", "classpath:db/test-copy")
                .load()
                .migrate();
        assertThat(result.migrations).extracting(m -> m.version).containsExactly("0.4", "0.5", "1", "2");
        var dataSource = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        transactions = new DataSourceTransactionManager(dataSource);
    }

    @BeforeEach
    void start() {
        jdbc.update("DELETE FROM test_copy");
        jdbc.update("DELETE FROM job_lock");
        owner = new AccountSyncStub();
        registry = new SimpleMeterRegistry();
        copies = new Copies(jdbc, registry, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @AfterEach
    void stop() {
        owner.close();
    }

    // ── AC-7: an empty copy is filled in pages ────────────────────────────────────────────────────────────────────

    @Test
    void anEmptyCopyIsFilledFromTheOwnerInPagesOf500() {   // AC-7
        owner.users(1234);

        assertThat(job("pod-a").run("empty")).isEqualTo(ResyncJob.Outcome.FINISHED);

        assertThat(rows()).isEqualTo(1234);
        assertThat(owner.calls).hasValue(3);   // 500, 500, 234
        assertThat(owner.pageSizes).containsOnly(500);
        assertThat(resyncRows("applied")).isEqualTo(1234);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM test_copy WHERE name LIKE 'user-%' AND status = 'ACTIVE'"
                + " AND name_version = 3", Integer.class)).isEqualTo(1234);
    }

    @Test
    void anOwnerWithExactlyAFullPageAnswersAnEmptyLastPage() {
        owner.users(500);

        assertThat(job("pod-a").run("weekly")).isEqualTo(ResyncJob.Outcome.FINISHED);

        assertThat(rows()).isEqualTo(500);
        assertThat(owner.calls).hasValue(2);   // 500, then 0 with next_after_id empty
    }

    @Test
    void aRemovedAccountIsCopiedAsDeleted() {
        owner.add(AccountSyncItem.newBuilder().setUserId(UUID.randomUUID().toString()).setRole(Role.CUSTOMER)
                .setStatus(AccountStatus.REMOVED).setUsername("gone").setVersion(9).build());

        job("pod-a").run("empty");

        assertThat(jdbc.queryForObject("SELECT status FROM test_copy", String.class)).isEqualTo(Copies.DELETED);
    }

    @Test
    void aVideoSyncItemSetsTheVideoAndItsChannelNameWhichANewerRenameKeeps() {
        jdbc.update("DELETE FROM test_video_copy");
        CopyTable videoCopy = CopyTable.builder("test_video_copy").key("video_id")
                .group("video", "version", "vendor_id", "status", "title")
                .groupBy("channel", "channel_name_version", "vendor_id", "channel_name")
                .build();
        UUID anna = UUID.randomUUID();
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        SyncSource videos = (afterId, size) -> new SyncPage(List.of(   // what VID-07's items map to: two writes each
                new SyncPage.Row("video", first, Map.of("vendor_id", anna, "status", "AVAILABLE", "title", "a"), 2),
                new SyncPage.Row("channel", first, Map.of("channel_name", "ChefAnna"), 3),
                new SyncPage.Row("video", second, Map.of("vendor_id", anna, "status", "AVAILABLE", "title", "b"), 1),
                new SyncPage.Row("channel", second, Map.of("channel_name", "ChefAnna"), 3)), "");
        copies.apply(videoCopy, "video", second, Map.of("vendor_id", anna, "status", "AVAILABLE", "title", "b"), 1, NOW);
        copies.applyToRow(videoCopy, "channel", second, Map.of("channel_name", "AnnaCooks"), 4);   // a newer rename

        JobLock lock = new JobLock(jdbc, "pod-a", Duration.ofSeconds(5), Duration.ofSeconds(1));
        new ResyncJob("test", videoCopy, videos, copies, lock, transactions, jdbc, registry, 500, Duration.ZERO, WEEKLY)
                .run("empty");

        assertThat(jdbc.queryForMap("SELECT title, channel_name FROM test_video_copy WHERE video_id = ?", first))
                .containsEntry("title", "a").containsEntry("channel_name", "ChefAnna");
        assertThat(jdbc.queryForObject("SELECT channel_name FROM test_video_copy WHERE video_id = ?", String.class,
                second)).isEqualTo("AnnaCooks");
        assertThat(registry.get("copy.resync.rows").tag("table", "test_video_copy").tag("result", "applied")
                .counter().count()).isEqualTo(2);   // first's two writes; second's are both older
    }

    // ── AC-8: the resync never overwrites a newer event ───────────────────────────────────────────────────────────

    @Test
    void aRowANewerEventAlreadyChangedKeepsItsVersion() {   // AC-8
        owner.users(3);
        UUID id = owner.ids().get(1);
        copies.apply(TEST_COPY, "name", id, Map.of("name", "from-event", "status", "ACTIVE"), 8, NOW);   // version 8

        job("pod-a").run("weekly");   // the owner's page still has version 3

        assertThat(jdbc.queryForMap("SELECT name, name_version FROM test_copy WHERE id = ?", id))
                .containsEntry("name", "from-event").containsEntry("name_version", 8L);
        assertThat(resyncRows("applied")).isEqualTo(2);
        assertThat(resyncRows("stale")).isEqualTo(1);
    }

    @Test
    void theResyncRowsAreNotCountedAsEvents() {
        owner.users(3);

        job("pod-a").run("empty");

        assertThat(registry.find("copy.apply").counters()).isEmpty();
        assertThat(registry.find("copy.apply.lag").summaries()).isEmpty();
    }

    @Test
    void aSecondResyncChangesNothingAndDeletesNothingTheOwnerNoLongerHas() {
        owner.users(5);
        job("pod-a").run("empty");
        owner.remove(owner.ids().get(0));

        assertThat(job("pod-a").run("weekly")).isEqualTo(ResyncJob.Outcome.FINISHED);

        assertThat(rows()).isEqualTo(5);   // deletions only come through events
        assertThat(resyncRows("stale")).isEqualTo(4);
    }

    // ── AC-9: one pod at a time ───────────────────────────────────────────────────────────────────────────────────

    @Test
    void whileOnePodResyncsTheOtherDoesNothing() throws Exception {   // AC-9
        owner.users(10);
        CountDownLatch insidePage = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SyncSource slow = (afterId, size) -> {
            insidePage.countDown();
            await(release);
            return owner.source().page(afterId, size);
        };
        CompletableFuture<ResyncJob.Outcome> first =
                CompletableFuture.supplyAsync(() -> job("pod-a", slow, 500).run("weekly"));
        assertThat(insidePage.await(10, TimeUnit.SECONDS)).isTrue();

        assertThat(job("pod-b").run("weekly")).isEqualTo(ResyncJob.Outcome.BUSY);

        release.countDown();
        assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(ResyncJob.Outcome.FINISHED);
        assertThat(rows()).isEqualTo(10);
    }

    @Test
    void theLeaseIsNamedAfterTheServiceAndTheTable() {
        assertThat(job("pod-a").jobName()).isEqualTo("test.resync-test-copy");
    }

    @Test
    void forTheSchedulerItIsTheWeeklyJobUnderItsLeaseName() {
        ResyncJob job = job("pod-a");

        assertThat(job.name()).isEqualTo("test.resync-test-copy");
        assertThat(job.cron()).isEqualTo(WEEKLY);
    }

    @Test
    void theSchedulersRunResyncsUnderTheLeaseItHoldsAndThrowsWhenTheOwnerFails() {
        owner.users(700);
        JobLock lock = new JobLock(jdbc, "pod-a", Duration.ofSeconds(5), Duration.ofSeconds(1));
        ResyncJob job = job("pod-a");

        assertThat(lock.tryRunWithContext(job.name(), job::run)).isTrue();   // what JobScheduler does
        assertThat(rows()).isEqualTo(700);

        owner.failOnCall = owner.calls.get() + 1;
        assertThatThrownBy(() -> lock.tryRunWithContext(job.name(), job::run)).hasMessageContaining("UNAVAILABLE");
    }

    // ── AC-10: the owner fails on page 2 ──────────────────────────────────────────────────────────────────────────

    @Test
    void whenTheOwnerFailsOnPage2Page1StaysAndTheNextRunCompletes() {   // AC-10
        owner.users(1234);
        owner.failOnCall = 2;
        Logger logger = (Logger) LoggerFactory.getLogger(ResyncJob.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            assertThat(job("pod-a").run("weekly")).isEqualTo(ResyncJob.Outcome.FAILED);
        } finally {
            logger.detachAppender(logs);
        }

        assertThat(rows()).isEqualTo(500);   // page 1 stays applied
        assertThat(logs.list).filteredOn(e -> e.getLevel() == Level.WARN)   // a WARN is logged
                .singleElement().satisfies(e -> {
                    assertThat(e.getFormattedMessage()).isEqualTo("copy.resync_failed");
                    assertThat(e.getKeyValuePairs()).extracting(kv -> kv.key + "=" + kv.value)
                            .contains("table=test_copy", "page=2", "applied=500")
                            .anySatisfy(kv -> assertThat(kv).startsWith("error=").contains("UNAVAILABLE"));
                });
        assertThat(jdbc.queryForObject("SELECT last_error FROM job_lock WHERE name = 'test.resync-test-copy'",
                String.class)).contains("UNAVAILABLE");

        owner.failOnCall = 0;
        assertThat(job("pod-a").run("weekly")).isEqualTo(ResyncJob.Outcome.FINISHED);

        assertThat(rows()).isEqualTo(1234);
    }

    @Test
    void anOwnerThatNeverMovesOnIsStoppedInsteadOfAskedForever() {
        owner.users(3);
        SyncSource stuck = (afterId, size) -> new SyncPage(owner.source().page("", size).rows(), owner.ids().get(2).toString());

        assertThat(job("pod-a", stuck, 500).run("weekly")).isEqualTo(ResyncJob.Outcome.FAILED);

        assertThat(rows()).isEqualTo(3);
    }

    @Test
    void aBadRowRollsBackItsWholePage() {
        SyncSource bad = (afterId, size) -> new SyncPage(List.of(
                new SyncPage.Row("name", UUID.randomUUID(), Map.of("name", "ok", "status", "ACTIVE"), 1),
                new SyncPage.Row("name", UUID.randomUUID(), Map.of("name", "no status"), 1)), "");

        assertThat(job("pod-a", bad, 500).run("weekly")).isEqualTo(ResyncJob.Outcome.FAILED);

        assertThat(rows()).isZero();
        assertThat(resyncRows("applied")).isZero();   // nothing counted for a page that was rolled back
    }

    // ── Metrics and settings ──────────────────────────────────────────────────────────────────────────────────────

    @Test
    void theLastSuccessComesFromTheLeaseRow() {
        ResyncJob job = job("pod-a");
        assertThat(lastSuccess()).isNaN();
        owner.users(1);

        job.run("empty");

        assertThat(lastSuccess()).isGreaterThan(NOW.minus(Duration.ofDays(3650)).getEpochSecond());
    }

    @Test
    void thePageSizeIsBetween1And1000() {
        assertThatThrownBy(() -> job("pod-a", owner.source(), 0)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("is not 1 to 1000");
        assertThatThrownBy(() -> job("pod-a", owner.source(), 1001)).isInstanceOf(IllegalArgumentException.class);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────────────────────────────────────────

    private ResyncJob job(String pod) {
        return job(pod, owner.source(), 500);
    }

    private ResyncJob job(String pod, SyncSource source, int pageSize) {
        JobLock lock = new JobLock(jdbc, pod, Duration.ofSeconds(5), Duration.ofSeconds(1));
        return new ResyncJob("test", TEST_COPY, source, copies, lock, transactions, jdbc, registry, pageSize,
                Duration.ofMillis(1), WEEKLY);
    }

    private int rows() {
        return jdbc.queryForObject("SELECT count(*) FROM test_copy", Integer.class);
    }

    private double resyncRows(String result) {
        return registry.get("copy.resync.rows").tag("table", "test_copy").tag("result", result).counter().count();
    }

    private double lastSuccess() {
        return registry.get("copy.resync.last.success.timestamp").tag("table", "test_copy").gauge().value();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
