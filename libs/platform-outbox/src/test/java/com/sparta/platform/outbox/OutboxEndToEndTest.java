package com.sparta.platform.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.sparta.contracts.events.EventTypes;
import com.sparta.contracts.test.EventContract;
import com.sparta.platform.web.RequestIds;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * PLT-04 end to end, as a sending service runs it: Spring Boot with the platform starter (the catalogue's defaults:
 * poll 200 ms, batch 100, lease 30 s ...), Flyway on a real PostgreSQL (db/common, db/outbox, db/jobs), the relay
 * started by auto-configuration, and real SNS / SQS on LocalStack. AC-1, AC-2, AC-4, AC-10, the Envelope contract
 * and the 10,000-row backlog target.
 */
@SpringBootTest(classes = OutboxEndToEndTest.Service.class, webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "spring.application.name=account",
                "spring.flyway.enabled=true",
                "spring.grpc.server.port=0",
                "sparta.aws.account-id=000000000000",
                "sparta.email.from=no-reply@sparta.test",
        })
@Testcontainers
class OutboxEndToEndTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final InMemorySpanExporter SPANS = InMemorySpanExporter.create();

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("account").withUsername("account_app").withPassword("test-only-password");

    /** The same image as deploy/local/versions.env. */
    @Container
    static final LocalStackContainer AWS = new LocalStackContainer(DockerImageName.parse("localstack/localstack:4.14.0"));

    static SqsClient sqs;
    static String listenerQueue;

    /** A sending service: everything comes from auto-configuration, plus a tracer that keeps spans in memory. */
    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class Service {

        @Bean
        OpenTelemetry openTelemetry() {
            return OpenTelemetrySdk.builder().setTracerProvider(
                    SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(SPANS)).build()).build();
        }
    }

    @DynamicPropertySource
    static void connections(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", DB::getJdbcUrl);
        registry.add("spring.datasource.username", DB::getUsername);
        registry.add("spring.datasource.password", DB::getPassword);
        registry.add("spring.cloud.aws.endpoint", () -> AWS.getEndpoint().toString());
        registry.add("spring.cloud.aws.region.static", AWS::getRegion);
        registry.add("spring.cloud.aws.credentials.access-key", AWS::getAccessKey);
        registry.add("spring.cloud.aws.credentials.secret-key", AWS::getSecretKey);
    }

    /** What PLT-12 creates: the topic, and a listening service's queue subscribed to it with raw delivery. */
    @BeforeAll
    static void createTopicAndListener() {
        var credentials = StaticCredentialsProvider.create(
                AwsBasicCredentials.create(AWS.getAccessKey(), AWS.getSecretKey()));
        try (var sns = SnsClient.builder().endpointOverride(AWS.getEndpoint()).region(Region.of(AWS.getRegion()))
                .credentialsProvider(credentials).build()) {
            sqs = SqsClient.builder().endpointOverride(AWS.getEndpoint()).region(Region.of(AWS.getRegion()))
                    .credentialsProvider(credentials).build();
            String topicArn = sns.createTopic(t -> t.name("sparta-video-events")).topicArn();
            listenerQueue = sqs.createQueue(q -> q.queueName("chat-video-events")).queueUrl();
            String queueArn = sqs.getQueueAttributes(a -> a.queueUrl(listenerQueue)
                    .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
            sns.subscribe(s -> s.topicArn(topicArn).protocol("sqs").endpoint(queueArn)
                    .attributes(Map.of("RawMessageDelivery", "true")));
        }
    }

    @AfterAll
    static void close() {
        sqs.close();
    }

    @Autowired
    Outbox outbox;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    TransactionTemplate transaction;

    @Autowired
    OutboxRelay relay;

    @Autowired
    io.micrometer.core.instrument.MeterRegistry meters;

    @BeforeEach
    void empty() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS video_test (id uuid PRIMARY KEY, title text NOT NULL)");
        jdbc.execute("TRUNCATE outbox, video_test");
        sqs.purgeQueue(p -> p.queueUrl(listenerQueue));
        SPANS.reset();
        MDC.clear();
    }

    /** A feature's transaction: its change and its event, a real video.published sent the typed way (CON-01). */
    private UUID publishVideo() {
        UUID videoId = UUID.randomUUID();
        jdbc.update("INSERT INTO video_test (id, title) VALUES (?, 'A video')", videoId);
        return outbox.add(EventTypes.VIDEO_PUBLISHED, videoId, 0, OutboxTest.video(videoId, "D"));
    }

    /** Messages of the listener queue whose eventId is one of {@code ids}, until all arrived or {@code within}. */
    private static List<Message> receive(Set<UUID> ids, Duration within) {
        Set<String> wanted = new HashSet<>();
        ids.forEach(id -> wanted.add(id.toString()));
        List<Message> mine = new ArrayList<>();
        long end = System.nanoTime() + within.toNanos();
        while (mine.size() < wanted.size() && System.nanoTime() < end) {
            for (Message message : sqs.receiveMessage(r -> r.queueUrl(listenerQueue).maxNumberOfMessages(10)
                    .waitTimeSeconds(1).messageAttributeNames("All")).messages()) {
                sqs.deleteMessage(d -> d.queueUrl(listenerQueue).receiptHandle(message.receiptHandle()));
                var eventId = message.messageAttributes().get("eventId");
                if (eventId != null && wanted.contains(eventId.stringValue())) {
                    mine.add(message);
                }
            }
        }
        return mine;
    }

    private long count(String where) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE " + where, Long.class);
    }

    private static void await(String what, Duration within, BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + within.toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as(what + " within " + within).isLessThan(end);
            Thread.sleep(50);
        }
    }

    @Test
    void theRelayRunsInTheServiceWithTheCatalogueSettings() {
        assertThat(relay.isRunning()).isTrue();
    }

    @Test
    void aCommittedEventReachesTheListenerWithinOneSecond() throws Exception {              // AC-1
        UUID eventId = transaction.execute(status -> publishVideo());
        long committed = System.nanoTime();

        List<Message> received = receive(Set.of(eventId), Duration.ofSeconds(5));
        Duration took = Duration.ofNanos(System.nanoTime() - committed);
        assertThat(received).hasSize(1);
        assertThat(took).as("commit to listener").isLessThanOrEqualTo(Duration.ofSeconds(1));

        Message message = received.getFirst();
        EventContract.assertValid("video.published", message.body());          // the contract: Envelope and payload
        JsonNode body = MAPPER.readTree(message.body());
        assertThat(body.get("eventId").asString()).isEqualTo(eventId.toString());
        assertThat(body.get("type").asString()).isEqualTo("video.published");
        assertThat(message.messageAttributes().get("type").stringValue()).isEqualTo("video.published");
        assertThat(message.messageAttributes().get("schemaVersion").stringValue()).isEqualTo("1");
        assertThat(message.messageAttributes().get("eventId").stringValue()).isEqualTo(eventId.toString());
        await("marked published", Duration.ofSeconds(2), () -> count("published_at IS NOT NULL") == 1);
    }

    @Test
    void aRolledBackEventIsNeverSent() {                                                     // AC-2
        var eventId = new AtomicReference<UUID>();
        transaction.executeWithoutResult(status -> {
            eventId.set(publishVideo());
            status.setRollbackOnly();
        });
        assertThat(count("true")).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM video_test", Long.class)).isZero();
        assertThat(receive(Set.of(eventId.get()), Duration.ofSeconds(2))).isEmpty();
    }

    @Test
    void whileSnsIsDownWritesSucceedAndAllEventsArriveWhenItIsBack() throws Exception {     // AC-4
        var docker = DockerClientFactory.instance().client();
        Set<UUID> ids = new HashSet<>();
        docker.pauseContainerCmd(AWS.getContainerId()).exec();                   // the broker is "stopped"
        try {
            for (int i = 0; i < 10; i++) {
                ids.add(transaction.execute(status -> publishVideo()));          // business writes keep working
            }
            await("the relay tried and failed", Duration.ofSeconds(20), () -> count("attempts > 0") == 10);
            assertThat(count("published_at IS NULL")).isEqualTo(10);
        } finally {
            docker.unpauseContainerCmd(AWS.getContainerId()).exec();             // the broker is back
        }
        await("all 10 published", Duration.ofSeconds(30), () -> count("published_at IS NOT NULL") == 10);
        assertThat(receive(ids, Duration.ofSeconds(10))).hasSize(10);
    }

    @Test
    void theMessageCarriesTheRequestIdAndJoinsTheRequestsTrace() throws Exception {         // AC-10
        String requestId = RequestIds.newId();
        var request = OutboxEndToEndTest.tracer().spanBuilder("PUT /videos/{id}").startSpan();
        UUID eventId;
        MDC.put(RequestIds.MDC_KEY, requestId);
        try (var _ = request.makeCurrent()) {
            eventId = transaction.execute(status -> publishVideo());
        } finally {
            request.end();
            MDC.clear();
        }

        Message message = receive(Set.of(eventId), Duration.ofSeconds(5)).getFirst();
        assertThat(MAPPER.readTree(message.body()).get("requestId").asString()).isEqualTo(requestId);
        String traceparent = message.messageAttributes().get("traceparent").stringValue();
        assertThat(traceparent).startsWith("00-" + request.getSpanContext().getTraceId() + "-");
        // The listener's parent is the relay's publish span, itself a child of the request.
        var publish = SPANS.getFinishedSpanItems().stream()
                .filter(s -> s.getName().equals("publish sparta-video-events")).findFirst().orElseThrow();
        assertThat(publish.getParentSpanId()).isEqualTo(request.getSpanContext().getSpanId());
        assertThat(traceparent).isEqualTo("00-" + publish.getTraceId() + "-" + publish.getSpanId() + "-01");
    }

    private static io.opentelemetry.api.trace.Tracer tracer() {
        return OpenTelemetrySdk.builder().setTracerProvider(SdkTracerProvider.builder().build()).build()
                .getTracer("test");
    }

    /**
     * The spec's performance target (≤ 20 s with 1 relay). Runs in its own task on a quiet machine
     * ({@code ./gradlew :libs:platform-outbox:performanceTest}), not in {@code check}: on LocalStack each SNS call
     * takes 110-150 ms depending on the machine's load, which is most of the drain time. A small untimed backlog is
     * drained first, so a cold LocalStack (and a cold JVM) is not what gets measured.
     */
    @Test
    @org.junit.jupiter.api.Tag("performance")
    void aBacklogOfTenThousandEventsDrainsWithinTwentySeconds() throws Exception {          // performance target
        backlog(500);                                                            // warm-up, not timed
        await("the warm-up drained", Duration.ofSeconds(30), () -> count("published_at IS NULL") == 0);
        var calls = meters.find("outbox.publish").timer();
        long callsBefore = calls == null ? 0 : calls.count();
        double millisBefore = calls == null ? 0 : calls.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS);

        backlog(10_000);
        long start = System.nanoTime();
        await("10,000 published", Duration.ofSeconds(60), () -> count("published_at IS NULL") == 0);
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        System.out.println("outbox backlog of 10,000 drained in " + took.toMillis() + " ms");
        calls = meters.find("outbox.publish").timer();
        if (calls != null) {
            long n = calls.count() - callsBefore;
            System.out.printf("SNS calls: %d, mean %.1f ms%n", n,
                    (calls.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS) - millisBefore) / Math.max(n, 1));
        }
        assertThat(took).as("drain time of 10,000 rows with 1 relay").isLessThanOrEqualTo(Duration.ofSeconds(20));
    }

    /** Writes {@code n} due rows while the relay is stopped, then starts it: a backlog, as after an outage. */
    private void backlog(int n) {
        relay.stop();
        try {
            List<UUID> ids = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                ids.add(com.sparta.platform.core.id.Ids.newId());
            }
            jdbc.batchUpdate("""
                    INSERT INTO outbox (id, destination, type, schema_version, aggregate_id, aggregate_version, payload)
                    VALUES (?, 'topic:sparta-video-events', 'video.published', 1, ?, 0, '{"n": 1}')""",
                    ids, 1_000, (ps, id) -> {
                        ps.setObject(1, id);
                        ps.setObject(2, UUID.randomUUID());
                    });
        } finally {
            relay.start();
        }
    }
}
