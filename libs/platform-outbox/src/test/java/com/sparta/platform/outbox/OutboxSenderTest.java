package com.sparta.platform.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;

import com.sparta.contracts.events.EventType;
import com.sparta.contracts.events.EventTypes;
import com.sparta.contracts.test.EventContract;
import com.sparta.contracts.test.EventExamples;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.outbox.OutboxMessages.Message;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ses.SesClient;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsAsyncClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The sender on LocalStack (PLT-04 sub-problem 3): a real SNS topic with a test queue subscribed to it (raw
 * delivery, as PLT-12 sets it up), and the sparta-jobs queue. AC-1 (broker half) and AC-7.
 */
@Testcontainers
class OutboxSenderTest {

    /** The same image as deploy/local/versions.env. */
    @Container
    static final LocalStackContainer AWS = new LocalStackContainer(DockerImageName.parse("localstack/localstack:4.14.0"));

    private static final String ACCOUNT = "000000000000";
    private static final String VIDEO_EVENTS = "topic:sparta-video-events";
    private static final OutboxTracing TRACING = new OutboxTracing(io.opentelemetry.api.OpenTelemetry.noop());
    private static final OutboxMetrics METRICS =
            new OutboxMetrics(new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    private static final String JOBS = "queue:sparta-jobs";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final String FROM = "no-reply@sparta.test";

    static SnsClient sns;
    static SesClient ses;
    static SqsAsyncClient sqsAsync;
    static SqsClient sqs;
    static String listenerQueue;
    static String jobsQueue;
    static OutboxSender sender;

    @BeforeAll
    static void createTopicAndQueues() {
        var credentials = StaticCredentialsProvider.create(
                AwsBasicCredentials.create(AWS.getAccessKey(), AWS.getSecretKey()));
        URI endpoint = AWS.getEndpoint();
        Region region = Region.of(AWS.getRegion());
        sns = SnsClient.builder().endpointOverride(endpoint).region(region).credentialsProvider(credentials).build();
        sqs = SqsClient.builder().endpointOverride(endpoint).region(region).credentialsProvider(credentials).build();
        sqsAsync = SqsAsyncClient.builder().endpointOverride(endpoint).region(region).credentialsProvider(credentials)
                .build();

        // What PLT-12 creates: the sender's topic, a listening service's queue subscribed to it, the jobs queue.
        String topicArn = sns.createTopic(t -> t.name("sparta-video-events")).topicArn();
        listenerQueue = sqs.createQueue(q -> q.queueName("test-video-listener")).queueUrl();
        String listenerArn = sqs.getQueueAttributes(a -> a.queueUrl(listenerQueue)
                .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
        sns.subscribe(s -> s.topicArn(topicArn).protocol("sqs").endpoint(listenerArn)
                .attributes(Map.of("RawMessageDelivery", "true")));
        jobsQueue = sqs.createQueue(q -> q.queueName("sparta-jobs")).queueUrl();

        // What PLT-02 and the Account specs set up in SES: the verified sender and one notice template.
        ses = SesClient.builder().endpointOverride(endpoint).region(region).credentialsProvider(credentials).build();
        ses.verifyEmailIdentity(v -> v.emailAddress(FROM));
        ses.createTemplate(t -> t.template(tpl -> tpl.templateName("password_changed")
                .subjectPart("Your SPARTA password was changed").textPart("Hello {{name}}, your password was changed.")));

        sender = sender(Duration.ofSeconds(2));
    }

    private static OutboxSender sender(Duration timeout) {
        return sender(timeout, FROM);
    }

    private static OutboxSender sender(Duration timeout, String from) {
        return new OutboxSender(sns, sqsAsync, new OutboxEmails(ses, MAPPER, from, timeout), new OutboxMessages(MAPPER),
                AWS.getRegion(), ACCOUNT, timeout, METRICS, TRACING);
    }

    @AfterAll
    static void close() {
        sns.close();
        sqs.close();
        sqsAsync.close();
        ses.close();
    }

    @BeforeEach
    void emptyQueues() {
        sqs.purgeQueue(p -> p.queueUrl(listenerQueue));
        sqs.purgeQueue(p -> p.queueUrl(jobsQueue));
    }

    private static OutboxRow row(String destination, String type, String payload) {
        return new OutboxRow(Ids.newId(), destination, type, 1, UUID.randomUUID(), 4, Ids.newId(), null,
                payload, Instant.now(), 0);
    }

    /** A row of the sender's machinery tests (batches, failures, sizes, emails): its type doesn't matter there. */
    private static OutboxRow row(String destination, String payload) {
        return row(destination, "test.ping", payload);
    }

    private static OutboxRow row(String destination) {
        return row(destination, "{\"n\": 1}");
    }

    /** A real event's row: the payload of its example in contracts/asyncapi/events.yaml (CON-01). */
    private static OutboxRow eventRow(EventType<?> type) {
        String example = EventExamples.of(type.type());
        String payload = type.enveloped() ? MAPPER.readTree(example).get("payload").toString() : example;
        return row(type.destination(), type.type(), payload);
    }

    /**
     * Reads messages from a queue until {@code expected} of this test's rows arrived (or 10 s passed), deleting
     * everything read. Messages of other tests are ignored: a call that "timed out" may still arrive later (at least
     * once), so the queue can hold strangers.
     */
    private static List<software.amazon.awssdk.services.sqs.model.Message> receive(String queueUrl,
            List<OutboxRow> sent, int expected) {
        Set<String> mine = new HashSet<>();
        sent.forEach(row -> mine.add(row.id().toString()));
        List<software.amazon.awssdk.services.sqs.model.Message> received = new ArrayList<>();
        long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (received.size() < expected && System.nanoTime() < end) {
            var batch = sqs.receiveMessage(r -> r.queueUrl(queueUrl).maxNumberOfMessages(10).waitTimeSeconds(1)
                    .messageAttributeNames("All")).messages();
            for (var message : batch) {
                sqs.deleteMessage(d -> d.queueUrl(queueUrl).receiptHandle(message.receiptHandle()));
                var eventId = message.messageAttributes().get("eventId");
                if (eventId != null && mine.contains(eventId.stringValue())) {
                    received.add(message);
                }
            }
        }
        return received;
    }

    private static List<String> eventIds(List<software.amazon.awssdk.services.sqs.model.Message> messages) {
        return messages.stream().map(m -> m.messageAttributes().get("eventId").stringValue()).toList();
    }

    @Test
    void theMessageContinuesTheRequestsTraceThroughThePublishSpan() {                         // AC-10, sender half
        var spans = io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter.create();
        var sdk = io.opentelemetry.sdk.OpenTelemetrySdk.builder().setTracerProvider(
                io.opentelemetry.sdk.trace.SdkTracerProvider.builder()
                        .addSpanProcessor(io.opentelemetry.sdk.trace.export.SimpleSpanProcessor.create(spans)).build())
                .build();
        var traced = new OutboxSender(sns, sqsAsync, null, new OutboxMessages(MAPPER), AWS.getRegion(), ACCOUNT,
                Duration.ofSeconds(2), METRICS, new OutboxTracing(sdk));
        var request = sdk.getTracer("test").spanBuilder("POST /videos").startSpan();
        String traceId = request.getSpanContext().getTraceId();
        String requestTraceparent = "00-" + traceId + "-" + request.getSpanContext().getSpanId() + "-01";
        request.end();

        OutboxRow ok = new OutboxRow(Ids.newId(), VIDEO_EVENTS, "test.ping", 1, UUID.randomUUID(), 0, Ids.newId(),
                requestTraceparent, "{\"n\": 1}", Instant.now(), 0);
        OutboxRow bad = new OutboxRow(Ids.newId(), "topic:sparta-missing-events", "test.ping", 1, UUID.randomUUID(), 0,
                null, requestTraceparent, "{\"n\": 1}", Instant.now(), 0);
        traced.send(List.of(ok, bad));

        var publishes = spans.getFinishedSpanItems().stream().filter(s -> s.getName().startsWith("publish ")).toList();
        assertThat(publishes).hasSize(2).allMatch(s -> s.getTraceId().equals(traceId)
                && s.getParentSpanId().equals(request.getSpanContext().getSpanId()));
        var okSpan = publishes.stream().filter(s -> s.getName().equals("publish sparta-video-events")).findFirst()
                .orElseThrow();
        var badSpan = publishes.stream().filter(s -> s.getName().equals("publish sparta-missing-events")).findFirst()
                .orElseThrow();
        assertThat(okSpan.getStatus().getStatusCode()).isNotEqualTo(io.opentelemetry.api.trace.StatusCode.ERROR);
        assertThat(badSpan.getStatus().getStatusCode()).isEqualTo(io.opentelemetry.api.trace.StatusCode.ERROR);

        // The listener gets requestId and a traceparent in the request's trace, whose parent is the publish span.
        var message = receive(listenerQueue, List.of(ok), 1).getFirst();
        assertThat(MAPPER.readTree(message.body()).get("requestId").asString()).isEqualTo(ok.requestId().toString());
        assertThat(message.messageAttributes().get("traceparent").stringValue())
                .isEqualTo("00-" + traceId + "-" + okSpan.getSpanId() + "-01");
        sdk.close();
    }

    @Test
    void aTopicMessageReachesTheListenerAsTheEnvelopeWithItsAttributes() {                   // AC-1, broker half
        OutboxRow row = eventRow(EventTypes.VIDEO_PUBLISHED);
        var result = sender.send(List.of(row));
        assertThat(result.accepted()).containsExactly(row.id());
        assertThat(result.refused()).isEmpty();

        var message = receive(listenerQueue, List.of(row), 1).getFirst();
        EventContract.assertValid("video.published", message.body());        // the Envelope the sender built
        JsonNode body = MAPPER.readTree(message.body());
        assertThat(body.get("eventId").asString()).isEqualTo(row.id().toString());
        assertThat(body.get("type").asString()).isEqualTo("video.published");
        assertThat(body.get("aggregateId").asString()).isEqualTo(row.aggregateId().toString());
        assertThat(body.get("aggregateVersion").asLong()).isEqualTo(4);
        assertThat(body.get("requestId").asString()).isEqualTo(row.requestId().toString());
        assertThat(body.get("payload")).isEqualTo(MAPPER.readTree(row.payload()));

        var attributes = message.messageAttributes();
        assertThat(attributes.get("type").stringValue()).isEqualTo("video.published");
        assertThat(attributes.get("schemaVersion").dataType()).isEqualTo("Number");
        assertThat(attributes.get("schemaVersion").stringValue()).isEqualTo("1");
        assertThat(attributes.get("eventId").stringValue()).isEqualTo(row.id().toString());
    }

    @Test
    void aQueueMessageIsThePayloadOnly() {
        OutboxRow row = eventRow(EventTypes.PROCESS_VIDEO);
        assertThat(row.destination()).isEqualTo(JOBS);
        assertThat(sender.send(List.of(row)).accepted()).containsExactly(row.id());

        var message = receive(jobsQueue, List.of(row), 1).getFirst();
        EventContract.assertValid("process.video", message.body());          // the job itself, no Envelope
        assertThat(MAPPER.readTree(message.body())).isEqualTo(MAPPER.readTree(row.payload()));
        assertThat(message.messageAttributes().get("eventId").stringValue()).isEqualTo(row.id().toString());
        assertThat(message.messageAttributes().get("type").stringValue()).isEqualTo("process.video");
    }

    @Test
    void aBatchOfTwentyFiveForTwoDestinationsIsAllSent() {
        List<OutboxRow> rows = new ArrayList<>();
        IntStream.range(0, 20).forEach(i -> rows.add(row(VIDEO_EVENTS)));         // calls of 10 + 10
        IntStream.range(0, 5).forEach(i -> rows.add(row(JOBS)));                  // one call of 5

        var result = sender.send(rows);
        assertThat(result.accepted()).hasSize(25);
        assertThat(result.refused()).isEmpty();
        assertThat(eventIds(receive(listenerQueue, rows, 20))).hasSize(20).doesNotHaveDuplicates();
        assertThat(eventIds(receive(jobsQueue, rows, 5))).hasSize(5).doesNotHaveDuplicates();
    }

    @Test
    void aMissingTopicFailsOnlyItsOwnRow() {                                                  // AC-7, sender half
        List<OutboxRow> rows = new ArrayList<>();
        IntStream.range(0, 9).forEach(i -> rows.add(row(VIDEO_EVENTS)));
        OutboxRow bad = row("topic:sparta-missing-events");
        rows.add(4, bad);

        var result = sender.send(rows);
        assertThat(result.accepted()).hasSize(9).doesNotContain(bad.id());
        assertThat(result.refused()).containsOnlyKeys(bad.id());
        assertThat(result.refused().get(bad.id())).isNotBlank();
        assertThat(eventIds(receive(listenerQueue, rows, 9))).hasSize(9).doesNotContain(bad.id().toString());
    }

    @Test
    void bigMessagesAreSplitIntoCallsUnderTheBatchSizeLimit() {
        // 10 × 60 KB = 600 KB: more than one call may carry, so the sender makes several calls.
        String sixtyKb = "{\"text\": \"" + "x".repeat(60 * 1024) + "\"}";
        List<OutboxRow> rows = IntStream.range(0, 10).mapToObj(i -> row(VIDEO_EVENTS, sixtyKb)).toList();

        var result = sender.send(rows);
        assertThat(result.refused()).isEmpty();
        assertThat(result.accepted()).hasSize(10);
        assertThat(receive(listenerQueue, rows, 10)).hasSize(10);
    }

    @Test
    void aCallThatTimesOutRefusesAllItsRows() {
        List<OutboxRow> rows = List.of(row(VIDEO_EVENTS), row(VIDEO_EVENTS));
        var result = sender(Duration.ofMillis(1)).send(rows);
        assertThat(result.accepted()).isEmpty();
        assertThat(result.refused()).containsOnlyKeys(rows.get(0).id(), rows.get(1).id());
        // The SDK reports a 1 ms limit as a timeout or an abort, depending on timing: either way, refused.
        assertThat(result.refused().values()).allMatch(reason -> !reason.isBlank());
    }

    // ── Email rows through SES (sub-problem 5) ──────────────────────────────────────────────────────

    /** What LocalStack's SES has sent to {@code to} (its /_aws/ses endpoint lists every sent email). */
    private static List<JsonNode> sentTo(String to) throws Exception {
        try (var http = java.net.http.HttpClient.newHttpClient()) {
            var reply = http.send(java.net.http.HttpRequest.newBuilder(AWS.getEndpoint().resolve("/_aws/ses")).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            List<JsonNode> sent = new ArrayList<>();
            for (JsonNode message : MAPPER.readTree(reply.body()).get("messages")) {
                if (message.toString().contains(to)) {
                    sent.add(message);
                }
            }
            return sent;
        }
    }

    private static String emailPayload(String to) {
        return "{\"to\": \"" + to + "\", \"templateData\": {\"name\": \"Ana\"}}";
    }

    @Test
    void anEmailRowIsSentThroughSesWithItsTemplateAndData() throws Exception {
        OutboxRow email = row("email:password_changed", emailPayload("ana@example.test"));
        var result = sender.send(List.of(email));
        assertThat(result.refused()).isEmpty();
        assertThat(result.accepted()).containsExactly(email.id());

        List<JsonNode> sent = sentTo("ana@example.test");
        assertThat(sent).hasSize(1);
        String message = sent.getFirst().toString();
        assertThat(message).contains("password_changed").contains(FROM).contains("Ana");
    }

    @Test
    void emailsAndEventsGoOutInTheSameBatch() throws Exception {
        OutboxRow email = row("email:password_changed", emailPayload("ben@example.test"));
        OutboxRow event = row(VIDEO_EVENTS);
        var result = sender.send(List.of(email, event));
        assertThat(result.accepted()).containsExactlyInAnyOrder(email.id(), event.id());
        assertThat(sentTo("ben@example.test")).hasSize(1);
        assertThat(receive(listenerQueue, List.of(event), 1)).hasSize(1);
    }

    @Test
    void aMissingTemplateIsRefusedWithSesCodeAndNeverTheAddress() {
        OutboxRow email = row("email:account_vanished", emailPayload("cara@example.test"));
        var result = sender.send(List.of(email));
        assertThat(result.accepted()).isEmpty();
        assertThat(result.refused().get(email.id())).startsWith("SES ").doesNotContain("cara@example.test");
    }

    @Test
    void withoutASenderAddressEmailRowsAreRefusedNamingTheSetting() {
        OutboxRow email = row("email:password_changed", emailPayload("dan@example.test"));
        var result = sender(Duration.ofSeconds(2), null).send(List.of(email));
        assertThat(result.refused().get(email.id())).contains("sparta.email.from").contains("SPARTA_EMAIL_FROM");
    }

    @Test
    void anEmailPayloadWithoutAnAddressIsRefused() {
        OutboxRow email = row("email:password_changed", "{\"templateData\": {}}");
        assertThat(sender.send(List.of(email)).refused().get(email.id())).contains("no \"to\" address");
    }

    @Test
    void aServiceWithoutSesRefusesItsEmailRows() {
        OutboxRow email = row("email:password_changed", emailPayload("eve@example.test"));
        var noSes = new OutboxSender(sns, sqsAsync, null, new OutboxMessages(MAPPER), AWS.getRegion(), ACCOUNT,
                Duration.ofSeconds(2), METRICS, TRACING);
        assertThat(noSes.send(List.of(email)).refused().get(email.id())).isEqualTo("no SES client in this service");
    }

    // ── Calls of at most 10 messages and 256 KB (no broker needed) ────────────────────────────────

    private static Message message(int bodyBytes) {
        return new Message(Ids.newId(), "x".repeat(bodyBytes), "t", 1, null);
    }

    @Test
    void callsHoldAtMostTenMessages() {
        List<Message> batch = IntStream.range(0, 25).mapToObj(i -> message(10)).toList();
        assertThat(OutboxSender.calls(batch)).extracting(List::size).containsExactly(10, 10, 5);
    }

    @Test
    void callsHoldAtMost256KbAndKeepTheOrder() {
        List<Message> batch = IntStream.range(0, 5).mapToObj(i -> message(100 * 1024)).toList();
        var calls = OutboxSender.calls(batch);
        assertThat(calls).extracting(List::size).containsExactly(2, 2, 1);
        assertThat(calls.stream().flatMap(List::stream).toList()).containsExactlyElementsOf(batch);
        assertThat(calls).allMatch(call -> call.stream().mapToInt(Message::size).sum()
                <= OutboxSender.MAX_BYTES_PER_CALL);
    }

    @Test
    void anEmptyBatchMakesNoCall() {
        assertThat(OutboxSender.calls(List.of())).isEmpty();
    }
}
