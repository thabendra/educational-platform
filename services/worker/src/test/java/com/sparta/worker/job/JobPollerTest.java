package com.sparta.worker.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import io.opentelemetry.sdk.trace.data.SpanData;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsAsyncClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;
import software.amazon.awssdk.services.sqs.model.MessageSystemAttributeName;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

/**
 * The consumer on a real SQS queue (LocalStack): a job's message is hidden while it runs, deleted when it is over, let
 * go at once after a failed try or when the pod stops (WRK-01 AC-2, AC-5). Each test has its own queue, with a short
 * visibility timeout, so the 900 s / 300 s of AWS run here in seconds.
 */
@Testcontainers
class JobPollerTest {

    /** The same image as deploy/local/versions.env. */
    @Container
    static final LocalStackContainer AWS = new LocalStackContainer(DockerImageName.parse("localstack/localstack:4.14.0"));

    @RegisterExtension
    static final OpenTelemetryExtension OTEL = OpenTelemetryExtension.create();

    static SqsAsyncClient sqs;
    static final AtomicInteger QUEUES = new AtomicInteger();
    /** The long poll's wait in these tests (20 s on AWS): a stop waits for it. */
    static final Duration WAIT = Duration.ofSeconds(1);

    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final List<JobPoller> pollers = new ArrayList<>();
    /** The jobs the handlers saw, in order: videoId and receiveCount. */
    final List<JobHandler.Job> seen = new CopyOnWriteArrayList<>();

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

    @AfterEach
    void stopPollers() {
        pollers.forEach(JobPoller::stop);
    }

    static String queue(int visibilitySec) {
        return sqs.createQueue(request -> request.queueName("jobs-" + QUEUES.incrementAndGet())
                .attributes(Map.of(QueueAttributeName.VISIBILITY_TIMEOUT, String.valueOf(visibilitySec))))
                .join().queueUrl();
    }

    JobPoller poller(String queueUrl, JobHandler handler, Duration heartbeat) {
        JobPoller poller = new JobPoller(sqs, queueUrl, job -> {
            seen.add(job);
            handler.handle(job);
        }, heartbeat, WAIT, meters);
        pollers.add(poller);
        poller.start();
        return poller;
    }

    static void send(String queueUrl, String body) {
        sqs.sendMessage(request -> request.queueUrl(queueUrl).messageBody(body)).join();
    }

    static UUID sendJob(String queueUrl) {
        UUID video = UUID.randomUUID();
        send(queueUrl, JobMessageTest.body(UUID.randomUUID(), video, 1, "jpg"));
        return video;
    }

    /** Messages on the queue, hidden or not. */
    static int onQueue(String queueUrl) {
        Map<QueueAttributeName, String> attributes = sqs.getQueueAttributes(request -> request.queueUrl(queueUrl)
                .attributeNames(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES,
                        QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES_NOT_VISIBLE)).join().attributes();
        return Integer.parseInt(attributes.get(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES))
                + Integer.parseInt(attributes.get(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES_NOT_VISIBLE));
    }

    /** What another pod would get now (it hides what it gets, like a pod). */
    static List<Message> otherPodReceives(String queueUrl, int waitSec) {
        return sqs.receiveMessage(request -> request.queueUrl(queueUrl).maxNumberOfMessages(1)
                .waitTimeSeconds(waitSec)
                .messageSystemAttributeNames(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT)).join().messages();
    }

    double heartbeats() {
        return meters.counter(JobPoller.HEARTBEATS).count();
    }

    @Test
    void aJobThatReturnsHasItsMessageDeleted() {
        String queue = queue(30);
        UUID video = sendJob(queue);
        poller(queue, job -> { }, Duration.ofSeconds(10));

        await().atMost(10, TimeUnit.SECONDS).until(() -> onQueue(queue) == 0);
        assertThat(seen).singleElement().satisfies(job -> {
            assertThat(job.message().videoId()).isEqualTo(video);
            assertThat(job.receiveCount()).isEqualTo(1);
            assertThat(job.messageId()).isNotBlank();
        });
    }

    @Test
    void ac5LongJobNeverBecomesVisibleToAnotherPod() {
        // Visibility 3 s, a beat every 1 s, a job of 8 s: without the heartbeat it would reappear after 3 s.
        String queue = queue(3);
        sendJob(queue);
        CountDownLatch started = new CountDownLatch(1);
        poller(queue, job -> {
            started.countDown();
            Thread.sleep(8_000);
        }, Duration.ofSeconds(1));

        await().atMost(10, TimeUnit.SECONDS).until(() -> started.getCount() == 0);
        long until = System.nanoTime() + Duration.ofSeconds(7).toNanos();
        while (System.nanoTime() < until) {
            assertThat(otherPodReceives(queue, 1)).as("seen by another pod while the job runs").isEmpty();
        }
        await().atMost(10, TimeUnit.SECONDS).until(() -> onQueue(queue) == 0);
        assertThat(seen).hasSize(1);
        assertThat(heartbeats()).isGreaterThanOrEqualTo(5);
    }

    @Test
    void aFailedTryComesBackAtOnceNotAfterTheVisibilityTimeout() {
        String queue = queue(60);
        sendJob(queue);
        AtomicInteger tries = new AtomicInteger();
        poller(queue, job -> {
            if (tries.incrementAndGet() == 1) {
                throw new IllegalStateException("FFmpeg crashed");
            }
        }, Duration.ofSeconds(10));

        // Back well within the queue's 60 s: visibility 0.
        await().atMost(10, TimeUnit.SECONDS).until(() -> onQueue(queue) == 0);
        assertThat(seen).extracting(JobHandler.Job::receiveCount).containsExactly(1, 2);
    }

    @Test
    void ac2APodStoppedMidJobLetsAnotherPodFinishIt() {
        String queue = queue(60);
        UUID video = sendJob(queue);
        CountDownLatch started = new CountDownLatch(1);
        AtomicInteger interrupted = new AtomicInteger();
        JobPoller first = poller(queue, job -> {
            started.countDown();
            try {
                Thread.sleep(120_000);                       // a long encode
            } catch (InterruptedException e) {
                interrupted.incrementAndGet();
                throw e;
            }
        }, Duration.ofSeconds(10));
        await().atMost(10, TimeUnit.SECONDS).until(() -> started.getCount() == 0);

        long stopping = System.nanoTime();
        first.stop();
        assertThat(Duration.ofNanos(System.nanoTime() - stopping)).isLessThan(Duration.ofSeconds(5));
        assertThat(first.isRunning()).isFalse();
        assertThat(interrupted).hasValue(1);

        poller(queue, job -> { }, Duration.ofSeconds(10));    // the other pod
        await().atMost(10, TimeUnit.SECONDS).until(() -> onQueue(queue) == 0);
        assertThat(seen).hasSize(2).allSatisfy(job -> assertThat(job.message().videoId()).isEqualTo(video));
        assertThat(seen.get(1).receiveCount()).isEqualTo(2);
    }

    @Test
    void aMalformedMessageIsLeftAloneForTheDeadLetterQueue() throws Exception {
        String queue = queue(2);
        send(queue, "{\"jobId\":\"x\"}");
        JobPoller poller = poller(queue, job -> { }, Duration.ofSeconds(1));

        Thread.sleep(5_000);                                 // received about twice: never handled, never deleted
        poller.stop();
        assertThat(seen).isEmpty();
        await().atMost(10, TimeUnit.SECONDS).until(() -> !otherPodReceives(queue, 1).isEmpty());
        assertThat(onQueue(queue)).isEqualTo(1);
    }

    @Test
    void aHeartbeatSlowerThanTheVisibilityTimeoutTakesNoJob() throws Exception {
        String queue = queue(2);
        sendJob(queue);
        JobPoller poller = poller(queue, job -> { }, Duration.ofSeconds(5));

        Thread.sleep(3_000);
        poller.stop();
        assertThat(seen).isEmpty();
        List<Message> waiting = otherPodReceives(queue, 1);
        assertThat(waiting).singleElement().satisfies(message -> assertThat(message.attributes()
                .get(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT)).isEqualTo("1"));
    }

    @Test
    void stopWhileWaitingForAMessageEndsWithTheLongPoll() {
        JobPoller poller = poller(queue(30), job -> { }, Duration.ofSeconds(10));
        await().pollDelay(Duration.ofSeconds(1)).atMost(5, TimeUnit.SECONDS).until(poller::isRunning);

        long stopping = System.nanoTime();
        poller.stop();
        assertThat(Duration.ofNanos(System.nanoTime() - stopping)).isLessThan(WAIT.plusSeconds(4));
        poller.stop();                                       // twice is harmless
        assertThat(poller.isRunning()).isFalse();
    }

    @Test
    void aJobTheLastLongPollGetsWhileStoppingIsLetGoAtOnce() throws Exception {
        // A long poll of 5 s is in flight when the pod stops; a job arrives during it. Cancelling would leave SQS to
        // hand it to a receive no one reads and hide it for the queue's 60 s: the poller waits and lets it go.
        String queue = queue(60);
        JobPoller poller = new JobPoller(sqs, queue, seen::add, Duration.ofSeconds(10), Duration.ofSeconds(5), meters);
        pollers.add(poller);
        poller.start();
        Thread.sleep(1_500);                                 // the first long poll is waiting

        Thread stopping = Thread.ofPlatform().start(poller::stop);
        await().atMost(2, TimeUnit.SECONDS).until(() -> !poller.isRunning());
        Thread.sleep(300);
        UUID video = sendJob(queue);
        stopping.join(Duration.ofSeconds(15));

        assertThat(stopping.isAlive()).isFalse();
        assertThat(seen).as("no job starts while stopping").isEmpty();
        List<Message> back = otherPodReceives(queue, 2);     // well before the 60 s visibility timeout
        assertThat(back).singleElement().satisfies(message -> {
            assertThat(message.body()).contains(video.toString());
            assertThat(message.attributes().get(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT))
                    .as("received by the stopping poller, then let go").isEqualTo("2");
        });
    }

    @Test
    void theReceiveCountIsSqssOrOne() {
        assertThat(JobPoller.receiveCount(Message.builder().attributes(
                Map.of(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT, "4")).build())).isEqualTo(4);
        assertThat(JobPoller.receiveCount(Message.builder().build())).isEqualTo(1);
        assertThat(JobPoller.receiveCount(Message.builder().attributes(
                Map.of(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT, "x")).build())).isEqualTo(1);
    }

    @Test
    void theJobRunsInItsSpanAChildOfVideosTrace() {
        String queue = queue(30);
        String trace = "4bf92f3577b34da6a3ce929d0e0e4736";
        sqs.sendMessage(request -> request.queueUrl(queue)
                .messageBody(JobMessageTest.body(UUID.randomUUID(), UUID.randomUUID(), 1, "jpg"))
                .messageAttributes(Map.of("traceparent", MessageAttributeValue.builder().dataType("String")
                        .stringValue("00-" + trace + "-00f067aa0ba902b7-01").build()))).join();
        List<String> current = new CopyOnWriteArrayList<>();
        JobPoller poller = new JobPoller(sqs, queue, job -> current.add(JobTrace.currentTraceparent()),
                Duration.ofSeconds(10), WAIT, meters, new JobTrace(OTEL.getOpenTelemetry()));
        pollers.add(poller);
        poller.start();

        await().atMost(10, TimeUnit.SECONDS).until(() -> onQueue(queue) == 0);
        await().atMost(5, TimeUnit.SECONDS).until(() -> !OTEL.getSpans().isEmpty());
        SpanData span = OTEL.getSpans().getFirst();
        assertThat(span.getName()).isEqualTo("process sparta-jobs");
        assertThat(span.getTraceId()).isEqualTo(trace);
        assertThat(span.getParentSpanId()).isEqualTo("00f067aa0ba902b7");
        assertThat(current).containsExactly("00-" + trace + "-" + span.getSpanId() + "-01");
    }
}
