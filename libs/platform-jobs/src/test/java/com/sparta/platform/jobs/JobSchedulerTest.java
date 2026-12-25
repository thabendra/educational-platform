package com.sparta.platform.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * The scheduler in small Spring contexts on a real PostgreSQL; each context is one pod (PLT-07 AC-1 and
 * AC-12 through the scheduler, AC-8, failures, start-up checks). Test jobs run every second, so they get
 * no random wait.
 */
@Testcontainers
class JobSchedulerTest {

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("jobs").withUsername("jobs").withPassword("test-only-password");

    static JdbcTemplate jdbc;
    static DataSourceTransactionManager transactions;

    private final java.util.List<AnnotationConfigApplicationContext> pods = new java.util.ArrayList<>();

    @BeforeAll
    static void migrate() {
        Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
                .locations("classpath:db/jobs").load().migrate();
        var dataSource = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        transactions = new DataSourceTransactionManager(dataSource);
        jdbc.execute("""
                CREATE TABLE purge_test (
                    id         uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
                    created_at timestamptz NOT NULL);
                CREATE INDEX purge_test_created_at_idx ON purge_test (created_at);
                """);
    }

    @BeforeEach
    void reset() {
        jdbc.execute("TRUNCATE job_lock, purge_test");
        SlowJob.runs.set(0);
        SlowJob.atOnce.set(0);
        SlowJob.mostAtOnce.set(0);
        NoArgumentJob.runs.set(0);
    }

    @AfterEach
    void closePods() {
        pods.forEach(AnnotationConfigApplicationContext::close);
    }

    /** One pod: the beans the auto-configuration of step 4 will make, plus the given job beans. */
    private AnnotationConfigApplicationContext pod(String name, JdbcTemplate db, String purgeCron,
            Class<?>... jobBeans) {
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources()
                .addFirst(new MapPropertySource("test", Map.of("test.cron", "* * * * * *")));
        JobsProperties settings = new JobsProperties(new JobsProperties.Jobs(60, 20, 300),
                new JobsProperties.Purge(1000, 100, purgeCron, 60), new JobsProperties.Service(60_000L));
        context.registerBean(JobsProperties.class, () -> settings);
        context.registerBean(JobLock.class, () -> new JobLock(db, name, Duration.ofSeconds(2), Duration.ofMillis(500)));
        context.registerBean(PurgeRunner.class, () -> new PurgeRunner(db, transactions, 1000,
                Duration.ofMillis(100), Duration.ofMinutes(60), Duration.ofSeconds(60)));
        context.registerBean(MeterRegistry.class, SimpleMeterRegistry::new);
        context.registerBean(JobMetrics.class, () -> new JobMetrics(context.getBean(MeterRegistry.class), db));
        context.registerBean(JobScheduler.class, () -> new JobScheduler(context.getBeanProvider(JobLock.class),
                context.getBeanProvider(PurgeRunner.class), context.getBeanProvider(JobMetrics.class),
                context.getBeanProvider(JobsProperties.class), new Random()));
        for (Class<?> bean : jobBeans) {
            context.registerBean(bean);
        }
        pods.add(context);
        context.refresh();
        return context;
    }

    private AnnotationConfigApplicationContext pod(String name, Class<?>... jobBeans) {
        return pod(name, jdbc, "0 0 2 * * *", jobBeans);
    }

    private static double runs(AnnotationConfigApplicationContext pod, String job, String result) {
        return pod.getBean(MeterRegistry.class).counter("job.runs", "job", job, "result", result).count();
    }

    // --- jobs used by the tests ----------------------------------------------------------------

    static class SlowJob {
        static final AtomicInteger runs = new AtomicInteger();
        static final AtomicInteger atOnce = new AtomicInteger();
        static final AtomicInteger mostAtOnce = new AtomicInteger();

        @SpartaJob(name = "test.slow", cron = "${test.cron}")
        void run(JobContext context) throws InterruptedException {
            mostAtOnce.accumulateAndGet(atOnce.incrementAndGet(), Math::max);
            runs.incrementAndGet();
            Thread.sleep(400);
            context.reportProgress(3);
            atOnce.decrementAndGet();
        }
    }

    static class NoArgumentJob {
        static final AtomicInteger runs = new AtomicInteger();

        @SpartaJob(name = "test.no-argument", cron = "* * * * * *")
        void run() {
            runs.incrementAndGet();
        }
    }

    static class FailingJob {
        @SpartaJob(name = "test.failing", cron = "* * * * * *")
        void run() {
            throw new IllegalStateException("always fails");
        }
    }

    static class NightlyJob {
        @SpartaJob(name = "test.nightly", cron = "0 0 2 * * *")
        void run() {
        }
    }

    static class WrongArgumentJob {
        @SpartaJob(name = "test.wrong", cron = "* * * * * *")
        void run(String text) {
        }
    }

    static class WrongReturnJob {
        @SpartaJob(name = "test.wrong", cron = "* * * * * *")
        int run() {
            return 1;
        }
    }

    static class WrongNameJob {
        @SpartaJob(name = "test.Wrong_Name", cron = "* * * * * *")
        void run() {
        }
    }

    static class WrongCronJob {
        @SpartaJob(name = "test.wrong", cron = "every day")
        void run() {
        }
    }

    static class SameNameJob {
        @SpartaJob(name = "test.slow", cron = "* * * * * *")
        void run() {
        }
    }

    // --- tests -----------------------------------------------------------------------------------

    @Test
    void ofTwoPodsOnlyOneRunsEachStartAndTheOtherCountsSkipped() {                     // AC-1
        var a = pod("pod-a", SlowJob.class);
        var b = pod("pod-b", SlowJob.class);

        waitFor(() -> SlowJob.runs.get() >= 3, Duration.ofSeconds(10));
        waitFor(() -> runs(a, "test.slow", "skipped") + runs(b, "test.slow", "skipped") >= 2, Duration.ofSeconds(5));

        assertThat(SlowJob.mostAtOnce).as("never two runs at once").hasValue(1);
        double ok = runs(a, "test.slow", "ok") + runs(b, "test.slow", "ok");
        assertThat(ok).isGreaterThanOrEqualTo(2);
        assertThat(runs(a, "test.slow", "failed") + runs(b, "test.slow", "failed")).isZero();
        double rows = a.getBean(MeterRegistry.class).counter("job.rows.deleted", "job", "test.slow").count()
                + b.getBean(MeterRegistry.class).counter("job.rows.deleted", "job", "test.slow").count();
        assertThat(rows).as("reportProgress is counted").isGreaterThanOrEqualTo(6);
    }

    @Test
    void aMethodWithoutArgumentsRunsAndThePlaceholderCronIsResolved() {
        var a = pod("pod-a", NoArgumentJob.class, SlowJob.class);

        waitFor(() -> NoArgumentJob.runs.get() >= 2, Duration.ofSeconds(5));

        assertThat(a.getBean(JobScheduler.class).crons())
                .containsEntry("test.no-argument", "* * * * * *")
                .containsEntry("test.slow", "* * * * * *");
    }

    @Test
    void aScheduledJobBeanRunsAtItsCronUnderTheLeaseLikeAMethodJob() {
        var a = pod("pod-a", ScheduledJobRegistration.class);

        waitFor(() -> runs(a, "test.scheduled-bean", "ok") >= 2, Duration.ofSeconds(5));

        assertThat(a.getBean(JobScheduler.class).crons()).containsEntry("test.scheduled-bean", "* * * * * *");
        assertThat(ScheduledJobRegistration.heldLease).as("it ran with the scheduler's lease").isTrue();
    }

    @Test
    void aScheduledJobWithAWrongNameStopsStartUp() {
        assertThatThrownBy(() -> pod("pod-a", WrongScheduledJobRegistration.class))
                .hasStackTraceContaining("job name must look like 'service.lowercase-words': Wrong_Name");
    }

    /** How a library declares a job it makes per declaration: a ScheduledJob bean. */
    static class ScheduledJobRegistration {
        static volatile boolean heldLease;

        @Bean
        ScheduledJob scheduledBean() {
            return job("test.scheduled-bean", context -> heldLease = jdbc.queryForObject(
                    "SELECT locked_until > now() FROM job_lock WHERE name = 'test.scheduled-bean'", Boolean.class));
        }
    }

    static class WrongScheduledJobRegistration {
        @Bean
        ScheduledJob wrong() {
            return job("Wrong_Name", context -> { });
        }
    }

    private static ScheduledJob job(String name, java.util.function.Consumer<JobContext> body) {
        return new ScheduledJob() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String cron() {
                return "* * * * * *";
            }

            @Override
            public void run(JobContext context) {
                body.accept(context);
            }
        };
    }

    @Test
    void aFailingJobIsCountedAndKeepsItsSchedule() {
        var a = pod("pod-a", FailingJob.class);

        waitFor(() -> runs(a, "test.failing", "failed") >= 3, Duration.ofSeconds(6));

        assertThat(runs(a, "test.failing", "ok")).isZero();
        assertThat(jdbc.queryForObject("SELECT last_error FROM job_lock WHERE name = 'test.failing'", String.class))
                .isEqualTo("java.lang.IllegalStateException: always fails");
    }

    @Test
    void whenTheLeaseCantBeReadTheRunCountsFailedAndTheScheduleGoesOn() {
        var down = new JdbcTemplate(new DriverManagerDataSource("jdbc:postgresql://localhost:1/none", "x", "y"));
        var a = pod("pod-a", down, "0 0 2 * * *", NoArgumentJob.class);

        waitFor(() -> runs(a, "test.no-argument", "failed") >= 2, Duration.ofSeconds(6));

        assertThat(NoArgumentJob.runs).hasValue(0);
        assertThat(a.getBean(JobMetrics.class).lastSuccessSeconds("test.no-argument")).isNaN();
    }

    @Test
    void theLastSuccessMetricIsReadFromJobLockAndIsEmptyBeforeTheFirstSuccess() {      // AC-8
        var a = pod("pod-a", NightlyJob.class);
        var gauge = a.getBean(MeterRegistry.class).get("job.last.success.timestamp").tag("job", "test.nightly").gauge();
        assertThat(gauge.value()).isNaN();

        Instant threeDaysAgo = jdbc.queryForObject("SELECT now() - interval '3 days'", java.time.OffsetDateTime.class)
                .toInstant();
        jdbc.update("INSERT INTO job_lock (name, locked_until, locked_by, locked_at, last_success_at) "
                + "VALUES ('test.nightly', now(), 'pod-x', now(), now() - interval '3 days')");

        // The same on every pod, because it comes from the database.
        var b = pod("pod-b", NightlyJob.class);
        for (var pod : java.util.List.of(a, b)) {
            double seconds = pod.getBean(MeterRegistry.class).get("job.last.success.timestamp")
                    .tag("job", "test.nightly").gauge().value();
            assertThat(seconds).isCloseTo(threeDaysAgo.toEpochMilli() / 1000.0, org.assertj.core.data.Offset.offset(2.0));
        }
        assertThat(a.getBean(MeterRegistry.class).counter("job.runs", "job", "test.nightly", "result", "ok").count())
                .as("meters exist before the first run").isZero();
    }

    @Test
    void aPurgeStoppedByShutdownCommitsItsBatchReleasesTheLeaseAndEndsInTime() {        // AC-12
        jdbc.update("INSERT INTO purge_test (created_at) "
                + "SELECT now() - interval '91 days' - g * interval '1 second' FROM generate_series(1, 40000) g");
        // A pod whose purge runs every second (the purge cron of this test).
        var withPurge = pod("pod-a", jdbc, "* * * * * *", PurgeTestRegistration.class);

        JobScheduler scheduler = withPurge.getBean(JobScheduler.class);
        waitFor(() -> count() <= 37_000, Duration.ofSeconds(10));                       // a few batches done
        long start = System.nanoTime();
        withPurge.close();
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        long left = count();
        assertThat(left).as("batches are whole: nothing half deleted").isPositive().matches(n -> n % 1000 == 0);
        assertThat(took).as("ends well inside the 20 s grace time").isLessThan(Duration.ofSeconds(5));
        assertThat(scheduler.runningCount()).as("no run left on the stopped pod").isZero();
        assertThat(jdbc.queryForObject("SELECT locked_until <= now() FROM job_lock WHERE name = 'test.purge-test'",
                Boolean.class)).as("lease released").isTrue();
        assertThat(jdbc.queryForObject("SELECT last_success_at IS NOT NULL FROM job_lock WHERE name = 'test.purge-test'",
                Boolean.class)).isTrue();
    }

    /** How a service declares a purge: a PurgeRegistration bean. */
    static class PurgeTestRegistration {
        @Bean
        PurgeRegistration purgeTest() {
            return PurgeJob.register("test.purge-test", "purge_test", "created_at", Duration.ofDays(90), "");
        }
    }

    private static long count() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM purge_test", Long.class);
        return n == null ? 0 : n;
    }

    @Test
    void aWrongMethodShapeStopsStartUp() {
        assertThatThrownBy(() -> pod("pod-a", WrongArgumentJob.class)).hasStackTraceContaining(
                "must be a void instance method with no argument or one JobContext");
        assertThatThrownBy(() -> pod("pod-a", WrongReturnJob.class)).hasStackTraceContaining(
                "must be a void instance method");
    }

    @Test
    void aWrongNameOrCronOrTwoJobsWithOneNameStopStartUp() {
        assertThatThrownBy(() -> pod("pod-a", WrongNameJob.class)).hasStackTraceContaining("job name must look like");
        assertThatThrownBy(() -> pod("pod-a", WrongCronJob.class)).hasStackTraceContaining("has a wrong cron");
        assertThatThrownBy(() -> pod("pod-a", SlowJob.class, SameNameJob.class))
                .hasStackTraceContaining("two jobs are named test.slow");
    }

    private static void waitFor(BooleanSupplier condition, Duration max) {
        long end = System.nanoTime() + max.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("condition not met within " + max);
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }
}
