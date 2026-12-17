package com.sparta.platform.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The job lock on a real PostgreSQL (PLT-07). Each JobLock instance with its own holder name stands for
 * one pod; they share the database like the pods of one service do.
 */
@Testcontainers
class JobLockTest {

    private static final String JOB = "test.purge-things";
    private static final Duration LEASE = Duration.ofSeconds(1);
    private static final Duration RENEW = Duration.ofMillis(200);

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("jobs").withUsername("jobs_migrator").withPassword("test-only-password");

    static JdbcTemplate jdbc;

    /** Threads for the other pods (the common pool may have fewer threads than the pods of a test). */
    static final ExecutorService THREADS = Executors.newVirtualThreadPerTaskExecutor();

    @BeforeAll
    static void migrate() {
        var result = Flyway.configure()
                .dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
                .locations("classpath:db/jobs")
                .load()
                .migrate();
        assertThat(result.migrations).extracting(m -> m.version).containsExactly("0.5");
        jdbc = new JdbcTemplate(new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword()));
    }

    @BeforeEach
    void empty() {
        jdbc.update("DELETE FROM job_lock");
    }

    private static JobLock pod(String name) {
        return new JobLock(jdbc, name, LEASE, RENEW);
    }

    @Test
    void ofThreePodsStartingTogetherExactlyOneRunsTheJob() throws Exception {          // AC-1
        List<JobLock> pods = List.of(pod("pod-a"), pod("pod-b"), pod("pod-c"));
        CyclicBarrier together = new CyclicBarrier(pods.size());
        AtomicInteger runs = new AtomicInteger();

        List<CompletableFuture<Boolean>> results = new ArrayList<>();
        for (JobLock p : pods) {
            results.add(CompletableFuture.supplyAsync(() -> {
                await(together);
                return p.tryRun(JOB, () -> {
                    runs.incrementAndGet();
                    sleep(300);
                });
            }, THREADS));
        }

        List<Boolean> ran = results.stream().map(CompletableFuture::join).toList();
        assertThat(ran).containsExactlyInAnyOrder(true, false, false);
        assertThat(runs).hasValue(1);
    }

    @Test
    void theLeaseOfAPodThatDiedRunsOutAndAnotherPodTakesTheJob() {                       // AC-2
        // A pod took the lease and was killed: nobody renews or releases it.
        jdbc.update("INSERT INTO job_lock (name, locked_until, locked_by, locked_at) "
                + "VALUES (?, now() + interval '1 second', 'pod-dead', now())", JOB);
        JobLock other = pod("pod-b");
        AtomicInteger runs = new AtomicInteger();

        assertThat(other.tryRun(JOB, runs::incrementAndGet)).isFalse();
        sleep(1_200);
        assertThat(other.tryRun(JOB, runs::incrementAndGet)).isTrue();

        assertThat(runs).hasValue(1);
        assertThat(row().get("locked_by")).isEqualTo("pod-b");
        assertThat(row().get("last_success_at")).isNotNull();
    }

    @Test
    void aJobLongerThanTheLeaseKeepsItAndNoOtherPodStartsIt() throws Exception {        // AC-3
        JobLock a = pod("pod-a");
        JobLock b = pod("pod-b");
        CountDownLatch running = new CountDownLatch(1);
        AtomicBoolean aRunning = new AtomicBoolean(true);
        CompletableFuture<Boolean> longJob = CompletableFuture.supplyAsync(() -> a.tryRun(JOB, () -> {
            running.countDown();
            sleep(3_000);                                                       // three leases long
            aRunning.set(false);                                                // set before the release
        }), THREADS);
        assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();

        // pod-b keeps trying. It may get the job only after pod-a's job body has ended (pod-a released it).
        int refused = 0;
        while (!longJob.isDone()) {
            if (b.tryRun(JOB, () -> { })) {
                assertThat(aRunning).as("pod-b must not start the job while pod-a runs it").isFalse();
                break;
            }
            refused++;
            sleep(150);
        }
        assertThat(longJob.join()).isTrue();
        assertThat(refused).as("pod-b was refused all through pod-a's 3 s run").isGreaterThan(10);
        assertThat(b.tryRun(JOB, () -> { })).isTrue();
    }

    @Test
    void aHolderThatLostItsLeaseLeavesTheNewHoldersLeaseUntouched() throws Exception {   // AC-7
        JobLock a = pod("pod-a");
        JobLock b = pod("pod-b");
        CountDownLatch bRunning = new CountDownLatch(1);
        CountDownLatch bMayEnd = new CountDownLatch(1);
        AtomicBoolean aToldToStop = new AtomicBoolean();
        AtomicReference<CompletableFuture<Boolean>> bRun = new AtomicReference<>();

        boolean aRan = a.tryRunWithContext(JOB, context -> {
            // A long pause on pod-a: its lease runs out and pod-b takes the job. (pod-a's renewer may win
            // the race once and extend the lease again; then pod-b skips and the pause is repeated.)
            for (int attempt = 0; attempt < 5 && bRunning.getCount() > 0; attempt++) {
                jdbc.update("UPDATE job_lock SET locked_until = now() - interval '1 second' WHERE name = ?", JOB);
                CompletableFuture<Boolean> tried = CompletableFuture.supplyAsync(() -> b.tryRun(JOB, () -> {
                    bRunning.countDown();
                    await(bMayEnd);
                }), THREADS);
                waitFor(() -> bRunning.getCount() == 0 || tried.isDone(), Duration.ofSeconds(2));
                bRun.set(tried);
            }
            await(bRunning);
            // pod-a's renewer finds the row no longer its own, so the job is told to stop.
            aToldToStop.set(waitFor(context::shouldStop, Duration.ofSeconds(2)));
        });

        assertThat(aRan).isTrue();
        assertThat(aToldToStop).isTrue();
        Map<String, Object> afterARelease = row();
        assertThat(afterARelease.get("locked_by")).isEqualTo("pod-b");
        assertThat(lockedUntilIsAhead()).as("pod-b's lease is still held").isTrue();
        assertThat(afterARelease.get("last_success_at")).as("pod-a's late release wrote nothing").isNull();

        bMayEnd.countDown();
        assertThat(bRun.get().get(5, TimeUnit.SECONDS)).isTrue();
        assertThat(row().get("last_success_at")).isNotNull();
    }

    @Test
    void aFailingJobSavesTheErrorReleasesTheLeaseAndRethrows() {
        JobLock a = pod("pod-a");

        assertThatThrownBy(() -> a.tryRun(JOB, () -> {
            throw new IllegalStateException("batch 3 failed");
        })).isInstanceOf(IllegalStateException.class).hasMessage("batch 3 failed");

        Map<String, Object> r = row();
        assertThat(r.get("last_failure_at")).isNotNull();
        assertThat(r.get("last_success_at")).isNull();
        assertThat(r.get("last_error")).isEqualTo("java.lang.IllegalStateException: batch 3 failed");
        assertThat(lockedUntilIsAhead()).isFalse();
        assertThat(pod("pod-b").tryRun(JOB, () -> { })).as("the next run may start at once").isTrue();
    }

    @Test
    void aVeryLongErrorIsCutToTheColumnSize() {
        String longMessage = "x".repeat(2_000);
        assertThatThrownBy(() -> pod("pod-a").tryRun(JOB, () -> {
            throw new IllegalStateException(longMessage);
        })).isInstanceOf(IllegalStateException.class);

        assertThat((String) row().get("last_error")).hasSize(500);
    }

    @Test
    void aSuccessfulRunSavesTheSuccessAndReleasesTheLease() {
        AtomicReference<String> seenName = new AtomicReference<>();
        assertThat(pod("pod-a").tryRunWithContext(JOB, context -> {
            seenName.set(context.jobName());
            context.reportProgress(5);
        })).isTrue();

        assertThat(seenName).hasValue(JOB);
        Map<String, Object> r = row();
        assertThat(r.get("last_success_at")).isNotNull();
        assertThat(r.get("locked_by")).isEqualTo("pod-a");
        assertThat(lockedUntilIsAhead()).isFalse();
    }

    @Test
    void aStartWhileThePreviousRunOnTheSamePodGoesOnIsSkipped() {
        JobLock a = pod("pod-a");
        AtomicReference<Boolean> second = new AtomicReference<>();

        assertThat(a.tryRun(JOB, () -> second.set(a.tryRun(JOB, () -> { })))).isTrue();

        assertThat(second).hasValue(false);
    }

    @Test
    void differentJobsDoNotBlockEachOther() {
        JobLock a = pod("pod-a");
        AtomicReference<Boolean> other = new AtomicReference<>();

        assertThat(a.tryRun(JOB, () -> other.set(pod("pod-b").tryRun("test.other-job", () -> { })))).isTrue();

        assertThat(other).hasValue(true);
    }

    @Test
    void onShutdownARunningJobIsToldToStopAndNoNewRunStarts() {
        JobLock a = pod("pod-a");
        AtomicReference<Boolean> before = new AtomicReference<>();
        AtomicReference<Boolean> after = new AtomicReference<>();

        assertThat(a.tryRunWithContext(JOB, context -> {
            before.set(context.shouldStop());
            a.stop();
            after.set(context.shouldStop());
        })).isTrue();

        assertThat(before).hasValue(false);
        assertThat(after).hasValue(true);
        assertThat(lockedUntilIsAhead()).as("the lease is released on the way out").isFalse();
        assertThat(a.tryRun(JOB, () -> { })).isFalse();
    }

    @Test
    void tryStartTakesTheLeaseInTheCallerAndRunsTheJobWhereTheStarterSays() throws Exception {
        JobLock a = pod("pod-a");
        CountDownLatch jobMayEnd = new CountDownLatch(1);
        AtomicReference<String> ranOn = new AtomicReference<>();
        CompletableFuture<Void> background = new CompletableFuture<>();

        boolean started = a.tryStart(JOB, context -> {
            ranOn.set(Thread.currentThread().getName());
            await(jobMayEnd);
        }, held -> Thread.ofVirtual().name("background").start(() -> {
            held.run();
            background.complete(null);
        }));

        assertThat(started).isTrue();
        assertThat(lockedUntilIsAhead()).as("the lease is held when tryStart returns").isTrue();
        assertThat(pod("pod-b").tryRun(JOB, () -> { })).isFalse();
        jobMayEnd.countDown();
        background.get(5, TimeUnit.SECONDS);
        assertThat(ranOn).hasValue("background");
        assertThat(lockedUntilIsAhead()).isFalse();
        assertThat(row().get("last_success_at")).isNotNull();
    }

    @Test
    void tryStartDoesNotCallTheStarterWhenAnotherRunHoldsTheLease() {
        JobLock a = pod("pod-a");
        AtomicBoolean starterCalled = new AtomicBoolean();
        AtomicReference<Boolean> started = new AtomicReference<>();

        assertThat(pod("pod-b").tryRun(JOB, () -> started.set(a.tryStart(JOB, context -> { },
                held -> starterCalled.set(true))))).isTrue();

        assertThat(started).hasValue(false);
        assertThat(starterCalled).isFalse();
    }

    @Test
    void whenTheStarterFailsTheLeaseIsReleasedAndTheErrorSaved() {
        JobLock a = pod("pod-a");

        assertThatThrownBy(() -> a.tryStart(JOB, context -> { }, held -> {
            throw new IllegalStateException("no thread");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(lockedUntilIsAhead()).isFalse();
        assertThat(row().get("last_error")).isEqualTo("could not start: java.lang.IllegalStateException: no thread");
    }

    @Test
    void jobNamesMustBeServiceDotLowercaseWords() {
        JobLock a = pod("pod-a");
        for (String bad : List.of("purge", "Test.purge", "test.purge_things", "test.Purge", "test-x.purge")) {
            assertThatThrownBy(() -> a.tryRun(bad, () -> { }))
                    .as(bad).isInstanceOf(DataIntegrityViolationException.class)
                    .hasMessageContaining("job_lock_name_ck");
        }
        assertThat(a.tryRun("engagement.recount-2", () -> { })).isTrue();
    }

    @Test
    void theRenewMustBeShorterThanTheLease() {
        assertThatThrownBy(() -> new JobLock(jdbc, "pod-a", Duration.ofSeconds(60), Duration.ofSeconds(60)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JobLock(jdbc, "pod-a", Duration.ZERO, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aLongPodNameIsCutToTheColumnSize() {
        JobLock a = new JobLock(jdbc, "p".repeat(150), LEASE, RENEW);

        assertThat(a.tryRun(JOB, () -> { })).isTrue();

        assertThat(a.holder()).hasSize(100);
        assertThat(row().get("locked_by")).isEqualTo(a.holder());
    }

    private static Map<String, Object> row() {
        return jdbc.queryForMap("SELECT * FROM job_lock WHERE name = ?", JOB);
    }

    private static boolean lockedUntilIsAhead() {
        Boolean ahead = jdbc.queryForObject("SELECT locked_until > now() FROM job_lock WHERE name = ?",
                Boolean.class, JOB);
        return Boolean.TRUE.equals(ahead);
    }

    private static boolean waitFor(BooleanSupplier condition, Duration max) {
        long end = System.nanoTime() + max.toNanos();
        while (System.nanoTime() < end) {
            if (condition.getAsBoolean()) {
                return true;
            }
            sleep(20);
        }
        return condition.getAsBoolean();
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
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
