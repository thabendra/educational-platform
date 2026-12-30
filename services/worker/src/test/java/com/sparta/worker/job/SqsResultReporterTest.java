package com.sparta.worker.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;

import com.sparta.contracts.events.ProcessVideo;
import com.sparta.contracts.events.ProcessingResult.Reason;
import com.sparta.contracts.test.EventContract;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsAsyncClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;
import software.amazon.awssdk.services.sqs.model.QueueDoesNotExistException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The results as they arrive on a real sparta-results queue (LocalStack): the body matches events.yaml
 * (processing.result, EventContract), every field written (D99); the attributes are the outbox's: type,
 * schemaVersion, a UUIDv7 eventId and the job span's traceparent (D98).
 */
@Testcontainers
class SqsResultReporterTest {

    /** The same image as deploy/local/versions.env. */
    @Container
    static final LocalStackContainer AWS = new LocalStackContainer(DockerImageName.parse("localstack/localstack:4.14.0"));

    @RegisterExtension
    static final OpenTelemetryExtension OTEL = OpenTelemetryExtension.create();

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final AtomicInteger QUEUES = new AtomicInteger();

    static SqsAsyncClient sqs;

    String queue;
    SqsResultReporter reporter;

    @BeforeAll
    static void client() {
        sqs = SqsAsyncClient.builder().endpointOverride(AWS.getEndpoint()).region(Region.of(AWS.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(AWS.getAccessKey(), AWS.getSecretKey()))).build();
    }

    @AfterAll
    static void close() {
        sqs.close();
    }

    @BeforeEach
    void resultsQueue() {
        queue = sqs.createQueue(request -> request.queueName("sparta-results-" + QUEUES.incrementAndGet())).join()
                .queueUrl();
        reporter = SqsResultReporter.toQueue(sqs, queue);
    }

    static ProcessVideo job(int attempt) throws JobMessage.Malformed {
        return JobMessage.read(JobMessageTest.body(UUID.randomUUID(), UUID.randomUUID(), attempt, "jpg"));
    }

    static String meta(UUID videoId) {
        return new StreamMeta(List.of(720, 480, 360, 240), 95, 1280, 720, "streams/" + videoId + "/master.m3u8",
                "streams/" + videoId + "/manifest.mpd", "thumbnails/" + videoId + "/1.jpg").json();
    }

    /** The one message on the queue, with its attributes. */
    Message received() {
        List<Message> messages = sqs.receiveMessage(request -> request.queueUrl(queue).maxNumberOfMessages(10)
                .waitTimeSeconds(5).messageAttributeNames("All")).join().messages();
        assertThat(messages).hasSize(1);
        return messages.getFirst();
    }

    int onQueue() {
        return Integer.parseInt(sqs.getQueueAttributes(request -> request.queueUrl(queue)
                .attributeNamesWithStrings("ApproximateNumberOfMessages")).join().attributesAsStrings()
                .get("ApproximateNumberOfMessages"));
    }

    @Test
    void doneCarriesMetaJsonsFields() throws Exception {
        ProcessVideo job = job(1);

        reporter.done(job, meta(job.videoId()));

        Message message = received();
        EventContract.assertValid("processing.result", message.body());
        JsonNode body = JSON.readTree(message.body());
        assertThat(body.get("jobId").stringValue()).isEqualTo(job.jobId().toString());
        assertThat(body.get("videoId").stringValue()).isEqualTo(job.videoId().toString());
        assertThat(body.get("attempt").asInt()).isEqualTo(1);
        assertThat(body.get("outcome").stringValue()).isEqualTo("DONE");
        assertThat(body.get("reason").isNull()).as("reason null for DONE").isTrue();
        assertThat(body.get("durationSec").asInt()).isEqualTo(95);
        assertThat(body.get("width").asInt()).isEqualTo(1280);
        assertThat(body.get("height").asInt()).isEqualTo(720);
        assertThat(body.get("qualities").toString()).isEqualTo("[720,480,360,240]");
        assertThat(body.get("hlsManifestKey").stringValue()).isEqualTo("streams/" + job.videoId() + "/master.m3u8");
        assertThat(body.get("dashManifestKey").stringValue()).isEqualTo("streams/" + job.videoId() + "/manifest.mpd");
        assertThat(body.get("thumbnailKey").stringValue()).isEqualTo("thumbnails/" + job.videoId() + "/1.jpg");
        assertThat(message.body().getBytes(StandardCharsets.UTF_8)).as("results are small").hasSizeLessThan(2048);
    }

    @Test
    void rejectedCarriesItsReasonAndNoStreams() throws Exception {
        ProcessVideo job = job(1);

        reporter.rejected(job, Reason.NOT_LANDSCAPE);

        String body = received().body();
        EventContract.assertValid("processing.result", body);
        JsonNode result = JSON.readTree(body);
        assertThat(result.get("outcome").stringValue()).isEqualTo("REJECTED");
        assertThat(result.get("reason").stringValue()).isEqualTo("NOT_LANDSCAPE");
        assertThat(result.get("qualities").isEmpty()).as("qualities empty, never null").isTrue();
        for (String field : List.of("durationSec", "width", "height", "hlsManifestKey", "dashManifestKey",
                "thumbnailKey")) {
            assertThat(result.has(field)).as(field + " written").isTrue();
            assertThat(result.get(field).isNull()).as(field + " null").isTrue();
        }
    }

    @Test
    void failedIsInternal() throws Exception {
        ProcessVideo job = job(3);

        reporter.failed(job);

        String body = received().body();
        EventContract.assertValid("processing.result", body);
        JsonNode result = JSON.readTree(body);
        assertThat(result.get("outcome").stringValue()).isEqualTo("FAILED");
        assertThat(result.get("reason").stringValue()).isEqualTo("INTERNAL");
    }

    @Test
    void theAttemptIsTheJobsOwnForVideosJobRow() throws Exception {
        reporter.failed(job(2));

        assertThat(JSON.readTree(received().body()).get("attempt").asInt()).isEqualTo(2);
    }

    @Test
    void theAttributesAreTheOutboxs() throws Exception {
        reporter.done(job(1), meta(UUID.randomUUID()));

        Map<String, MessageAttributeValue> attributes = received().messageAttributes();
        assertThat(attributes).containsOnlyKeys("type", "schemaVersion", "eventId");
        assertThat(attributes.get("type").dataType()).isEqualTo("String");
        assertThat(attributes.get("type").stringValue()).isEqualTo("processing.result");
        assertThat(attributes.get("schemaVersion").dataType()).isEqualTo("Number");
        assertThat(attributes.get("schemaVersion").stringValue()).isEqualTo("1");
        assertThat(UUID.fromString(attributes.get("eventId").stringValue()).version()).as("UUIDv7").isEqualTo(7);
    }

    @Test
    void eachResultHasItsOwnEventId() throws Exception {
        ProcessVideo job = job(1);
        reporter.rejected(job, Reason.NO_AUDIO);
        String first = received().messageAttributes().get("eventId").stringValue();
        resultsQueue();

        reporter.rejected(job, Reason.NO_AUDIO);

        assertThat(received().messageAttributes().get("eventId").stringValue()).isNotEqualTo(first);
    }

    @Test
    void theTraceparentIsTheJobSpans() throws Exception {
        Span span = OTEL.getOpenTelemetry().getTracer("test").spanBuilder("process sparta-jobs").startSpan();
        try (Scope _ = span.makeCurrent()) {
            reporter.rejected(job(1), Reason.THUMBNAIL_MISSING);
        } finally {
            span.end();
        }

        MessageAttributeValue traceparent = received().messageAttributes().get("traceparent");
        assertThat(traceparent.dataType()).isEqualTo("String");
        assertThat(traceparent.stringValue()).isEqualTo("00-" + span.getSpanContext().getTraceId() + "-"
                + span.getSpanContext().getSpanId() + "-01");
    }

    @Test
    void anUnreadableMetaJsonSendsNothing() throws Exception {
        ProcessVideo job = job(1);

        assertThatThrownBy(() -> reporter.done(job, "{\"width\":1280}")).isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("meta.json needs");
        assertThat(onQueue()).isZero();
    }

    @Test
    void aResultsQueueThatCanNotBeReachedIsUnsent() throws Exception {
        SqsResultReporter lost = SqsResultReporter.toQueue(sqs, queue + "-gone");

        assertThatThrownBy(() -> lost.failed(job(3))).isInstanceOf(ResultReporter.Unsent.class)
                .hasCauseInstanceOf(QueueDoesNotExistException.class)
                .hasMessage("the result was not accepted by sparta-results (QueueDoesNotExistException)");
    }

    @Test
    void anUnreadableMetaJsonIsNotUnsent() throws Exception {
        ProcessVideo job = job(1);

        assertThatThrownBy(() -> reporter.done(job, "not json")).isNotInstanceOf(ResultReporter.Unsent.class);
    }
}
