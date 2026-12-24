package com.sparta.platform.listener;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.sparta.contracts.events.Envelope;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsAsyncClient;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Receiving from real SQS queues on LocalStack, each with a DLQ after 5 receives (as PLT-12 creates them), into a real
 * PostgreSQL (PLT-05 sub-problem 5): AC-1 to AC-4 through SQS, concurrency, the pause when the database is down, and
 * shutdown.
 */
@Testcontainers
class QueuePollerTest {

    private static final String ACCOUNT = "000000000000";

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("chat").withUsername("chat").withPassword("test-only-password");

    /** The same image as deploy/local/versions.env. */
    @Container
    static final LocalStackContainer AWS = new LocalStackContainer(DockerImageName.parse("localstack/localstack:4.14.0"));

    static JdbcTemplate jdbc;
    static DataSourceTransactionManager transactions;
    static NamedParameterJdbcTemplate named;
    static SqsAsyncClient sqs;
    static final AtomicInteger QUEUES = new AtomicInteger();

    /** The handlers of a listening service; one queue per test, so tests never see each other's messages. */
    static class Handlers {
        final Map<UUID, AtomicInteger> tries = new ConcurrentHashMap<>();
        final AtomicInteger running = new AtomicInteger();
        final AtomicInteger mostAtOnce = new AtomicInteger();
        volatile CountDownLatch release = new CountDownLatch(0);
        volatile CountDownLatch started = new CountDownLatch(0);
        final String queue;

        Handlers(String queue) {
            this.queue = queue;
        }

        void ok(Envelope<JsonNode> event) {
            jdbc.update("INSERT INTO notice_test (event_id) VALUES (?)", event.eventId());
        }

        void flaky(Envelope<JsonNode> event) {
            if (tries.computeIfAbsent(event.eventId(), id -> new AtomicInteger()).incrementAndGet() <= 2) {
                throw new IllegalStateException("not yet");
            }
            ok(event);
        }

        void slow(Envelope<JsonNode> event) throws InterruptedException {
            int now = running.incrementAndGet();
            mostAtOnce.accumulateAndGet(now, Math::max);
            Thread.sleep(300);
            running.decrementAndGet();
            ok(event);
        }

        void blocking(Envelope<JsonNode> event) throws InterruptedException {
            started.countDown();
            release.await(10, TimeUnit.SECONDS);
            ok(event);
        }

        void always(Envelope<JsonNode> event) {
            throw new IllegalStateException("a bug in this handler");
        }
    }

    /**
     * Registers every method of {@link Handlers} as {@code @SpartaListener(queue = <this test's queue>, type =
     * "test.<method>")}: an annotation's queue must be a constant, so it is built here for each test's own queue.
     * The poller's machinery is tested with made-up types, so their payload stays JSON.
     */
    private static ListenerRegistry registry(Handlers handlers) throws Exception {
        var registry = new ListenerRegistry();
        for (String type : new String[] {"ok", "flaky", "always", "slow", "blocking"}) {
            var method = Handlers.class.getDeclaredMethod(type, Envelope.class);
            SpartaListener listener = org.springframework.core.annotation.AnnotationUtils.synthesizeAnnotation(
                    Map.of("queue", handlers.queue, "type", "test." + type, "dedupe", true), SpartaListener.class,
                    method);
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(registry, "add", handlers, method, listener);
        }
        return registry;
    }

    private String queue;
    private String queueUrl;
    private String dlqUrl;
    private Handlers handlers;
    private QueuePoller poller;

    @BeforeAll
    static void setUpInfrastructure() {
        Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
                .locations("classpath:db/common", "classpath:db/listener").load().migrate();
        var dataSource = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        transactions = new DataSourceTransactionManager(dataSource);
        named = new NamedParameterJdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE notice_test (id bigserial PRIMARY KEY, event_id uuid NOT NULL)");
        sqs = SqsAsyncClient.builder().endpointOverride(AWS.getEndpoint()).region(Region.of(AWS.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(AWS.getAccessKey(), AWS.getSecretKey()))).build();
    }

    @AfterAll
    static void close() {
        sqs.close();
    }

    /** A fresh queue with its DLQ (5 receives) and a 1 s visibility timeout, so retries come quickly. */
    @BeforeEach
    void createQueue() throws Exception {
        queue = "sparta-test" + QUEUES.incrementAndGet() + "--events";
        dlqUrl = sqs.createQueue(q -> q.queueName(queue + "-dlq")).join().queueUrl();
        String dlqArn = sqs.getQueueAttributes(a -> a.queueUrl(dlqUrl).attributeNames(QueueAttributeName.QUEUE_ARN))
                .join().attributes().get(QueueAttributeName.QUEUE_ARN);
        sqs.createQueue(q -> q.queueName(queue).attributes(Map.of(
                QueueAttributeName.VISIBILITY_TIMEOUT, "1",
                QueueAttributeName.REDRIVE_POLICY,
                "{\"deadLetterTargetArn\":\"" + dlqArn + "\",\"maxReceiveCount\":\"5\"}"))).join();
        // The URL the service builds itself (S4): region + account id + name.
        queueUrl = ListenerContainers.queueUrl(AWS.getRegion(), ACCOUNT, queue);
        handlers = new Handlers(queue);
        jdbc.execute("TRUNCATE processed_events, notice_test");
    }

    @AfterEach
    void stopPoller() {
        if (poller != null) {
            poller.stop(Duration.ofSeconds(5));
        }
    }

    private QueuePoller start(int batchSize, int concurrency, PlatformTransactionManagerChoice database)
            throws Exception {
        var runner = new HandlerRunner(database == PlatformTransactionManagerChoice.DOWN ? new DatabaseDown()
                : transactions, new ProcessedEvents(named), Duration.ofSeconds(45));
        var handling = new MessageHandling(new ListenerDispatcher(registry(handlers), runner,
                JsonMapper.builder().build()), QueueContract.load(),
                new ListenerMetrics(new io.micrometer.core.instrument.simple.SimpleMeterRegistry()));
        poller = new QueuePoller(sqs, queue, queueUrl, batchSize, concurrency, Duration.ofSeconds(1),
                Duration.ofSeconds(5), handling);
        poller.start();
        return poller;
    }

    enum PlatformTransactionManagerChoice { UP, DOWN }

    /** PostgreSQL is unreachable: no transaction can start. */
    static final class DatabaseDown extends AbstractPlatformTransactionManager {
        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            throw new CannotCreateTransactionException("Connection refused");
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }
    }

    /** Sends one event as PLT-04's relay does: the Envelope body and its attributes. */
    private UUID send(String type, UUID eventId) {
        String body = """
                {"eventId":"%s","type":"%s","schemaVersion":1,"occurredAt":"2026-12-18T10:15:30.123Z",
                 "aggregateId":"%s","aggregateVersion":1,"requestId":null,"payload":{}}"""
                .formatted(eventId, type, UUID.randomUUID());
        sqs.sendMessage(m -> m.queueUrl(queueUrl).messageBody(body).messageAttributes(Map.of(
                "type", string(type), "eventId", string(eventId.toString()),
                "schemaVersion", MessageAttributeValue.builder().dataType("Number").stringValue("1").build()))).join();
        return eventId;
    }

    private UUID send(String type) {
        return send(type, UUID.randomUUID());
    }

    private static MessageAttributeValue string(String value) {
        return MessageAttributeValue.builder().dataType("String").stringValue(value).build();
    }

    /** Messages still in a queue, visible or being handled. */
    private long inQueue(String url) {
        var attributes = sqs.getQueueAttributes(a -> a.queueUrl(url).attributeNames(
                QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES,
                QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES_NOT_VISIBLE)).join().attributes();
        return Long.parseLong(attributes.get(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES))
                + Long.parseLong(attributes.get(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES_NOT_VISIBLE));
    }

    private static long notices() {
        return jdbc.queryForObject("SELECT count(*) FROM notice_test", Long.class);
    }

    private static void await(String what, Duration within, BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + within.toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as(what + " within " + within).isLessThan(end);
            Thread.sleep(50);
        }
    }

    @Test
    void anEventIsHandledOnceAndDeleted() throws Exception {                                  // AC-1
        start(10, 5, PlatformTransactionManagerChoice.UP);
        UUID eventId = send("test.ok");
        await("handled", Duration.ofSeconds(10), () -> notices() == 1);
        await("deleted", Duration.ofSeconds(5), () -> inQueue(queueUrl) == 0);
        assertThat(jdbc.queryForObject("SELECT event_id FROM processed_events WHERE consumer = ?", UUID.class, queue))
                .isEqualTo(eventId);
    }

    @Test
    void theSameEventSentThreeTimesIsHandledOnceAndAllCopiesAreDeleted() throws Exception {  // AC-2
        start(10, 5, PlatformTransactionManagerChoice.UP);
        UUID eventId = UUID.randomUUID();
        for (int i = 0; i < 3; i++) {
            send("test.ok", eventId);
        }
        await("all copies deleted", Duration.ofSeconds(10), () -> inQueue(queueUrl) == 0);
        assertThat(notices()).isEqualTo(1);
    }

    @Test
    void aFailedMessageComesBackAndIsHandledOnceWhenItWorks() throws Exception {             // AC-3
        start(10, 5, PlatformTransactionManagerChoice.UP);
        UUID eventId = send("test.flaky");
        await("handled on the third try", Duration.ofSeconds(15), () -> notices() == 1);
        await("deleted", Duration.ofSeconds(5), () -> inQueue(queueUrl) == 0);
        assertThat(handlers.tries.get(eventId).get()).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_events", Long.class)).isEqualTo(1);
    }

    @Test
    void aMessageThatAlwaysFailsEndsInTheDlqAfterFiveTries() throws Exception {             // AC-4
        start(10, 5, PlatformTransactionManagerChoice.UP);
        send("test.always");
        await("moved to the DLQ", Duration.ofSeconds(30), () -> inQueue(dlqUrl) == 1);
        assertThat(inQueue(queueUrl)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_events", Long.class)).isZero();
    }

    @Test
    void neverMoreHandlersRunAtOnceThanTheQueuesConcurrency() throws Exception {
        start(10, 3, PlatformTransactionManagerChoice.UP);
        for (int i = 0; i < 12; i++) {
            send("test.slow");
        }
        await("all handled", Duration.ofSeconds(20), () -> notices() == 12);
        assertThat(handlers.mostAtOnce.get()).isBetween(2, 3);
    }

    @Test
    void whenTheDatabaseIsDownPollingPausesAfterThreeFailures() throws Exception {
        var started = start(1, 1, PlatformTransactionManagerChoice.DOWN);
        send("test.ok");
        await("paused", Duration.ofSeconds(15), started::isPaused);
        assertThat(inQueue(queueUrl)).as("the message is kept, never deleted").isEqualTo(1);
    }

    @Test
    void onStopARunningHandlerFinishesAndItsMessageIsDeleted() throws Exception {
        handlers.started = new CountDownLatch(1);
        handlers.release = new CountDownLatch(1);
        var started = start(10, 5, PlatformTransactionManagerChoice.UP);
        send("test.blocking");
        assertThat(handlers.started.await(10, TimeUnit.SECONDS)).isTrue();

        var stopped = new CountDownLatch(1);
        Thread.ofVirtual().start(() -> {
            started.stop(Duration.ofSeconds(10));
            stopped.countDown();
        });
        assertThat(stopped.await(300, TimeUnit.MILLISECONDS)).as("waits for the running handler").isFalse();
        handlers.release.countDown();
        assertThat(stopped.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(notices()).isEqualTo(1);
        await("deleted", Duration.ofSeconds(5), () -> inQueue(queueUrl) == 0);
        poller = null;
    }

    @Test
    void aHandlerSlowerThanTheStopTimeoutLeavesItsMessageInTheQueue() throws Exception {
        handlers.started = new CountDownLatch(1);
        handlers.release = new CountDownLatch(1);
        var started = start(10, 5, PlatformTransactionManagerChoice.UP);
        send("test.blocking");
        assertThat(handlers.started.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(started.stop(Duration.ofMillis(200))).isFalse();
        assertThat(notices()).isZero();
        assertThat(inQueue(queueUrl)).isEqualTo(1);
        handlers.release.countDown();
        poller = null;
    }

    @Test
    void stoppingAnIdlePollerDoesNotWaitForTheLongPoll() throws Exception {
        var started = start(10, 5, PlatformTransactionManagerChoice.UP);
        Thread.sleep(300);                                               // inside a long poll now
        long begin = System.nanoTime();
        assertThat(started.stop(Duration.ofSeconds(5))).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - begin)).isLessThan(Duration.ofSeconds(3));
        assertThat(started.isRunning()).isFalse();
        poller = null;
    }
}
