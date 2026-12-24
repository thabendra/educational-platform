package com.sparta.platform.listener;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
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
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.sparta.contracts.events.Channels;
import com.sparta.contracts.events.Envelope;
import com.sparta.contracts.events.EventTypes;
import com.sparta.contracts.events.VideoPublished;
import com.sparta.platform.outbox.Outbox;
import com.sparta.platform.web.RequestIds;

import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchRequestEntry;

/**
 * PLT-04 and PLT-05 together, as two services run them: Spring Boot with the platform starter (the catalogue's
 * defaults), Flyway on a real PostgreSQL (db/common, db/outbox, db/listener, db/jobs), and real SNS / SQS on LocalStack.
 * The outbox sends Video's events; the listener reads Chat's queue, subscribed to Video's topic with raw delivery and a
 * DLQ after 5 receives, as PLT-12 creates it. AC-1, AC-2 and AC-12 end to end, and the performance target.
 */
@SpringBootTest(classes = ListenerEndToEndTest.Service.class, webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "spring.application.name=chat",
                "spring.flyway.enabled=true",
                "spring.grpc.server.port=0",
                "sparta.aws.account-id=000000000000",
        })
@Testcontainers
class ListenerEndToEndTest {

    private static final String QUEUE = Channels.CHAT_VIDEO_EVENTS;
    private static final InMemorySpanExporter SPANS = InMemorySpanExporter.create();

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("chat").withUsername("chat_app").withPassword("test-only-password");

    /** The same image as deploy/local/versions.env. */
    @Container
    static final LocalStackContainer AWS = new LocalStackContainer(DockerImageName.parse("localstack/localstack:4.14.0"));

    static SqsClient sqs;
    static String queueUrl;

    /** What Chat's handler saw, per call. */
    record Seen(UUID eventId, String requestId, String traceId) {
    }

    /** Chat's feature code: a complete handler, as a feature spec writes it. */
    static class ChatVideos {
        final List<Seen> seen = new CopyOnWriteArrayList<>();
        private final JdbcTemplate jdbc;

        ChatVideos(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @SpartaListener(queue = Channels.CHAT_VIDEO_EVENTS, type = EventTypes.Names.VIDEO_PUBLISHED)
        void onPublished(Envelope<VideoPublished> event) {
            jdbc.update("INSERT INTO chat_video_test (event_id, video_id) VALUES (?, ?)",
                    event.eventId(), event.payload().videoId().toString());
            seen.add(new Seen(event.eventId(), MDC.get(RequestIds.MDC_KEY),
                    Span.current().getSpanContext().getTraceId()));
        }
    }

    /** One service with both libraries; a tracer that keeps spans in memory. */
    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class Service {

        @Bean
        ChatVideos chatVideos(JdbcTemplate jdbc) {
            jdbc.execute("CREATE TABLE IF NOT EXISTS chat_video_test (id bigserial PRIMARY KEY, event_id uuid NOT NULL,"
                    + " video_id text NOT NULL)");
            return new ChatVideos(jdbc);
        }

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

    /** What PLT-12 creates: Video's topic, Chat's queue with its DLQ, subscribed with raw delivery. */
    @BeforeAll
    static void createTopicAndQueue() {
        var credentials = StaticCredentialsProvider.create(
                AwsBasicCredentials.create(AWS.getAccessKey(), AWS.getSecretKey()));
        sqs = SqsClient.builder().endpointOverride(AWS.getEndpoint()).region(Region.of(AWS.getRegion()))
                .credentialsProvider(credentials).build();
        try (var sns = SnsClient.builder().endpointOverride(AWS.getEndpoint()).region(Region.of(AWS.getRegion()))
                .credentialsProvider(credentials).build()) {
            String topicArn = sns.createTopic(t -> t.name("sparta-video-events")).topicArn();
            String dlqUrl = sqs.createQueue(q -> q.queueName(QUEUE + "-dlq")).queueUrl();
            String dlqArn = sqs.getQueueAttributes(a -> a.queueUrl(dlqUrl).attributeNames(QueueAttributeName.QUEUE_ARN))
                    .attributes().get(QueueAttributeName.QUEUE_ARN);
            queueUrl = sqs.createQueue(q -> q.queueName(QUEUE).attributes(Map.of(
                    QueueAttributeName.REDRIVE_POLICY,
                    "{\"deadLetterTargetArn\":\"" + dlqArn + "\",\"maxReceiveCount\":\"5\"}"))).queueUrl();
            String queueArn = sqs.getQueueAttributes(a -> a.queueUrl(queueUrl)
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
    ChatVideos chat;

    @Autowired
    MeterRegistry meters;

    @BeforeEach
    void empty() {
        jdbc.execute("TRUNCATE outbox, processed_events, chat_video_test");
        chat.seen.clear();
        SPANS.reset();
        MDC.clear();
    }

    /** Video's side: a change and its event, in one transaction, sent the typed way (CON-01). */
    private UUID publishVideo() {
        UUID videoId = UUID.randomUUID();
        return transaction.execute(status -> outbox.add(EventTypes.VIDEO_PUBLISHED, videoId, 0,
                new VideoPublished(videoId, UUID.randomUUID(), "Tech Talks", 1, "Intro", "D", "thumb.jpg", 61,
                        Instant.parse("2026-12-24T10:00:00Z"))));
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private double messages(String result) {
        var counter = meters.find("listener.messages").tags("queue", QUEUE, "type", "video.published",
                "result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    private long inQueue() {
        var attributes = sqs.getQueueAttributes(a -> a.queueUrl(queueUrl).attributeNames(
                QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES,
                QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES_NOT_VISIBLE)).attributes();
        return Long.parseLong(attributes.get(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES))
                + Long.parseLong(attributes.get(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES_NOT_VISIBLE));
    }

    private static void await(String what, Duration within, BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + within.toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as(what + " within " + within).isLessThan(end);
            Thread.sleep(50);
        }
    }

    @Test
    void anEventFromTheOutboxIsHandledOnceMarkedAndDeleted() throws Exception {               // AC-1
        UUID eventId = publishVideo();
        await("handled by Chat", Duration.ofSeconds(10),
                () -> count("SELECT count(*) FROM chat_video_test WHERE event_id = ?", eventId) == 1);
        assertThat(count("SELECT count(*) FROM processed_events WHERE consumer = ? AND event_id = ?", QUEUE, eventId))
                .isEqualTo(1);
        await("deleted from the queue", Duration.ofSeconds(10), () -> inQueue() == 0);
    }

    @Test
    void theSameEventSentThreeTimesByTheRelayIsHandledOnce() throws Exception {              // AC-2
        double okBefore = messages("ok");
        double duplicateBefore = messages("duplicate");
        UUID eventId = publishVideo();
        await("handled", Duration.ofSeconds(10), () -> chat.seen.size() == 1);

        for (int copy = 2; copy <= 3; copy++) {
            // As after a relay crash between send and mark: the row looks unsent and goes out again, same eventId.
            await("marked published", Duration.ofSeconds(5),
                    () -> count("SELECT count(*) FROM outbox WHERE published_at IS NOT NULL") == 1);
            jdbc.update("UPDATE outbox SET published_at = NULL, next_attempt_at = now() WHERE id = ?", eventId);
            double duplicates = duplicateBefore + copy - 1;
            await("copy " + copy + " skipped", Duration.ofSeconds(10), () -> messages("duplicate") >= duplicates);
        }

        assertThat(chat.seen).hasSize(1);
        assertThat(count("SELECT count(*) FROM chat_video_test")).isEqualTo(1);
        assertThat(messages("ok") - okBefore).isEqualTo(1);
        assertThat(messages("duplicate") - duplicateBefore).isEqualTo(2);
        await("all copies deleted", Duration.ofSeconds(10), () -> inQueue() == 0);
    }

    @Test
    void theHandlerKnowsTheRequestAndJoinsItsTrace() throws Exception {                     // AC-12
        String requestId = RequestIds.newId();
        var tracer = OpenTelemetrySdk.builder().setTracerProvider(
                SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(SPANS)).build()).build()
                .getTracer("video");
        Span request = tracer.spanBuilder("POST /videos").startSpan();
        UUID eventId;
        MDC.put(RequestIds.MDC_KEY, requestId);
        try (var _ = request.makeCurrent()) {
            eventId = publishVideo();
        } finally {
            request.end();
            MDC.clear();
        }

        await("handled", Duration.ofSeconds(10), () -> chat.seen.size() == 1);
        Seen seen = chat.seen.getFirst();
        assertThat(seen.eventId()).isEqualTo(eventId);
        assertThat(seen.requestId()).isEqualTo(requestId);
        assertThat(seen.traceId()).isEqualTo(request.getSpanContext().getTraceId());

        // request → publish (relay) → process (listener): one trace.
        await("spans ended", Duration.ofSeconds(5), () -> SPANS.getFinishedSpanItems().stream()
                .anyMatch(s -> s.getName().equals("process " + QUEUE)));
        SpanData publish = span("publish sparta-video-events");
        SpanData process = span("process " + QUEUE);
        assertThat(publish.getParentSpanId()).isEqualTo(request.getSpanContext().getSpanId());
        assertThat(process.getParentSpanId()).isEqualTo(publish.getSpanId());
        assertThat(process.getTraceId()).isEqualTo(request.getSpanContext().getTraceId());
    }

    private static SpanData span(String name) {
        return SPANS.getFinishedSpanItems().stream().filter(s -> s.getName().equals(name)).findFirst().orElseThrow();
    }

    /**
     * The spec's performance target: 1,000 events through one queue at concurrency 5 (events.yaml x-consumer for
     * Chat's queue) handled in 30 s or less. Runs in its own task ({@code ./gradlew
     * :libs:platform-listener:performanceTest}). The messages go straight into the queue, so only the listener is
     * timed; a small untimed batch warms LocalStack up first.
     */
    @Test
    @Tag("performance")
    void aThousandEventsAreHandledWithinThirtySeconds() throws Exception {
        sendDirectly(50);                                                        // warm-up, not timed
        await("warm-up handled", Duration.ofSeconds(30), () -> count("SELECT count(*) FROM chat_video_test") == 50);

        long start = System.nanoTime();
        sendDirectly(1_000);
        await("1,050 handled", Duration.ofSeconds(90), () -> count("SELECT count(*) FROM chat_video_test") == 1_050);
        Duration took = Duration.ofNanos(System.nanoTime() - start);
        System.out.println("listener: 1,000 events handled in " + took.toMillis() + " ms");
        assertThat(took).as("1,000 events at concurrency 5").isLessThanOrEqualTo(Duration.ofSeconds(30));
    }

    /** {@code n} events straight into Chat's queue, as the relay sends them (Envelope body and attributes). */
    private static void sendDirectly(int n) {
        List<SendMessageBatchRequestEntry> batch = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            UUID eventId = UUID.randomUUID();
            String body = ListenerDispatcherTest.example("video.published", eventId);
            Map<String, MessageAttributeValue> attributes = new HashMap<>();
            attributes.put("type", MessageAttributeValue.builder().dataType("String").stringValue("video.published")
                    .build());
            attributes.put("eventId", MessageAttributeValue.builder().dataType("String")
                    .stringValue(eventId.toString()).build());
            batch.add(SendMessageBatchRequestEntry.builder().id(eventId.toString()).messageBody(body)
                    .messageAttributes(attributes).build());
            if (batch.size() == 10) {
                List<SendMessageBatchRequestEntry> entries = List.copyOf(batch);
                sqs.sendMessageBatch(b -> b.queueUrl(queueUrl).entries(entries));
                batch.clear();
            }
        }
        if (!batch.isEmpty()) {
            List<SendMessageBatchRequestEntry> entries = List.copyOf(batch);
            sqs.sendMessageBatch(b -> b.queueUrl(queueUrl).entries(entries));
        }
    }
}
