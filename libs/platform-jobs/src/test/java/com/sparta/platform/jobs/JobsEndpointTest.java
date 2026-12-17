package com.sparta.platform.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.platform.core.error.ErrorReply;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * The jobs management endpoint's operations on a real PostgreSQL (PLT-07 AC-9 and the list). The HTTP
 * paths on the management port are tested end to end in services/hello.
 */
@Testcontainers
class JobsEndpointTest {

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("jobs").withUsername("jobs").withPassword("test-only-password");

    static JdbcTemplate jdbc;
    static DataSourceTransactionManager transactions;

    private final List<AnnotationConfigApplicationContext> pods = new ArrayList<>();

    @BeforeAll
    static void migrate() {
        Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
                .locations("classpath:db/jobs").load().migrate();
        var dataSource = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        transactions = new DataSourceTransactionManager(dataSource);
    }

    @BeforeEach
    void reset() {
        jdbc.execute("TRUNCATE job_lock");
        ManualJob.mayEnd = new CountDownLatch(0);
        ManualJob.runs = 0;
    }

    @AfterEach
    void closePods() {
        pods.forEach(AnnotationConfigApplicationContext::close);
    }

    static class ManualJob {
        static volatile CountDownLatch mayEnd = new CountDownLatch(0);
        static volatile int runs;

        @SpartaJob(name = "test.manual", cron = "0 0 2 * * *")
        void run() throws InterruptedException {
            runs++;
            assertThat(mayEnd.await(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    private JobsEndpoint endpoint(String podName, JdbcTemplate db) {
        var context = new AnnotationConfigApplicationContext();
        JobsProperties settings = new JobsProperties(new JobsProperties.Jobs(60, 20, 300),
                new JobsProperties.Purge(1000, 100, "0 0 2 * * *", 60), new JobsProperties.Service(60_000L));
        context.registerBean(JobsProperties.class, () -> settings);
        context.registerBean(JobLock.class, () -> new JobLock(db, podName, Duration.ofSeconds(2), Duration.ofMillis(500)));
        context.registerBean(PurgeRunner.class, () -> new PurgeRunner(db, transactions, 1000, Duration.ZERO,
                Duration.ofMinutes(1), Duration.ofSeconds(60)));
        context.registerBean(MeterRegistry.class, SimpleMeterRegistry::new);
        context.registerBean(JobMetrics.class, () -> new JobMetrics(context.getBean(MeterRegistry.class), db));
        context.registerBean(JobScheduler.class, () -> new JobScheduler(context.getBeanProvider(JobLock.class),
                context.getBeanProvider(PurgeRunner.class), context.getBeanProvider(JobMetrics.class),
                context.getBeanProvider(JobsProperties.class), new Random()));
        context.registerBean(ManualJob.class);
        pods.add(context);
        context.refresh();
        return new JobsEndpoint(context.getBean(JobScheduler.class), db);
    }

    private JobsEndpoint endpoint(String podName) {
        return endpoint(podName, jdbc);
    }

    @SuppressWarnings("unchecked")
    private static List<JobsEndpoint.JobView> list(JobsEndpoint endpoint) {
        WebEndpointResponse<Object> reply = endpoint.jobs();
        assertThat(reply.getStatus()).isEqualTo(200);
        return (List<JobsEndpoint.JobView>) reply.getBody();
    }

    private static ErrorReply.Body error(WebEndpointResponse<Object> reply) {
        assertThat(reply.getBody()).isInstanceOf(ErrorReply.class);
        ErrorReply.Body body = ((ErrorReply) reply.getBody()).error();
        assertThat(body.requestId()).isNotBlank();
        return body;
    }

    @Test
    void listsEveryJobWithItsCronBeforeItHasEverRun() {
        assertThat(list(endpoint("pod-a"))).containsExactly(
                new JobsEndpoint.JobView("test.manual", "0 0 2 * * *", null, null, null, null));
    }

    @Test
    void aManualRunAnswers202RunsTheJobAndTheListShowsTheSuccess() {
        JobsEndpoint a = endpoint("pod-a");

        WebEndpointResponse<Object> reply = a.run("test.manual", "run");

        assertThat(reply.getStatus()).isEqualTo(202);
        assertThat(reply.getBody()).isEqualTo(Map.of("job", "test.manual", "status", "started"));
        waitFor(() -> list(a).getFirst().lastSuccessAt() != null);
        assertThat(ManualJob.runs).isEqualTo(1);
        assertThat(list(a).getFirst().runningOn()).isNull();
    }

    @Test
    void whileAnotherPodRunsTheJobAManualRunAnswers409AndTheListShowsThatPod() {       // AC-9
        JobsEndpoint a = endpoint("pod-a");
        JobsEndpoint b = endpoint("pod-b");
        ManualJob.mayEnd = new CountDownLatch(1);
        assertThat(b.run("test.manual", "run").getStatus()).isEqualTo(202);

        WebEndpointResponse<Object> reply = a.run("test.manual", "run");

        assertThat(reply.getStatus()).isEqualTo(409);
        ErrorReply.Body body = error(reply);
        assertThat(body.code()).isEqualTo("JOB_RUNNING");
        assertThat(body.message()).isEqualTo("This job is already running.");
        assertThat(list(a).getFirst().runningOn()).as("every pod shows the holder").isEqualTo("pod-b");
        ManualJob.mayEnd.countDown();
        waitFor(() -> list(a).getFirst().runningOn() == null);
        assertThat(ManualJob.runs).isEqualTo(1);
    }

    @Test
    void anUnknownJobOrActionAnswers404() {
        JobsEndpoint a = endpoint("pod-a");

        WebEndpointResponse<Object> unknown = a.run("test.nope", "run");
        WebEndpointResponse<Object> wrongAction = a.run("test.manual", "delete");

        assertThat(unknown.getStatus()).isEqualTo(404);
        assertThat(error(unknown).code()).isEqualTo("NOT_FOUND");
        assertThat(wrongAction.getStatus()).isEqualTo(404);
        assertThat(ManualJob.runs).isZero();
    }

    @Test
    void theListShowsTheLastFailure() {
        jdbc.update("INSERT INTO job_lock (name, locked_until, locked_by, locked_at, last_failure_at, last_error) "
                + "VALUES ('test.manual', now(), 'pod-x', now(), now(), 'java.lang.IllegalStateException: boom')");

        JobsEndpoint.JobView view = list(endpoint("pod-a")).getFirst();

        assertThat(view.lastFailureAt()).isNotNull();
        assertThat(view.lastError()).isEqualTo("java.lang.IllegalStateException: boom");
        assertThat(view.runningOn()).isNull();
    }

    @Test
    void withTheDatabaseDownBothOperationsAnswer503() {
        var down = new JdbcTemplate(new DriverManagerDataSource("jdbc:postgresql://localhost:1/none", "x", "y"));
        JobsEndpoint a = endpoint("pod-a", down);

        assertThat(a.jobs().getStatus()).isEqualTo(503);
        WebEndpointResponse<Object> run = a.run("test.manual", "run");
        assertThat(run.getStatus()).isEqualTo(503);
        assertThat(error(run).code()).isEqualTo("SERVICE_UNAVAILABLE");
    }

    private static void waitFor(BooleanSupplier condition) {
        long end = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("condition not met within 5 s");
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
