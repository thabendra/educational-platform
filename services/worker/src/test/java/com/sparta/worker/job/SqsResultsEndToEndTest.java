package com.sparta.worker.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;

import com.sparta.contracts.events.ProcessVideo;
import com.sparta.contracts.events.ProcessingResult.Reason;
import com.sparta.contracts.test.EventContract;
import com.sparta.worker.WorkerProperties;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sqs.SqsAsyncClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * WRK-06's acceptance on real S3 and SQS (LocalStack): the consumer, the job rules and the real result on a real
 * sparta-results queue; the faults are injected in the steps and around the result. Each test has its own jobs queue
 * with a 3 s visibility timeout (900 s on AWS) and a 1 s heartbeat.
 */
@Testcontainers
class SqsResultsEndToEndTest {

    /** The same image as deploy/local/versions.env. */
    @Container
    static final LocalStackContainer AWS = new LocalStackContainer(DockerImageName.parse("localstack/localstack:4.14.0"));

    static final String RAW = "sparta-raw";
    static final String MEDIA = "sparta-media";
    static final int VISIBILITY_SEC = 3;
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final AtomicInteger QUEUES = new AtomicInteger();

    static S3Client s3;
    static SqsAsyncClient sqs;
    static MediaStore store;

    @TempDir
    Path temp;

    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final List<JobPoller> pollers = new ArrayList<>();
    final AtomicInteger stepRuns = new AtomicInteger();
    String jobs;
    String results;

    @BeforeAll
    static void clients() {
        var credentials = StaticCredentialsProvider.create(
                AwsBasicCredentials.create(AWS.getAccessKey(), AWS.getSecretKey()));
        s3 = S3Client.builder().endpointOverride(AWS.getEndpoint()).region(Region.of(AWS.getRegion()))
                .credentialsProvider(credentials).forcePathStyle(true).build();
        sqs = SqsAsyncClient.builder().endpointOverride(AWS.getEndpoint()).region(Region.of(AWS.getRegion()))
                .credentialsProvider(credentials).build();
        s3.createBucket(request -> request.bucket(RAW));
        s3.createBucket(request -> request.bucket(MEDIA));
        store = new MediaStore(s3, new WorkerProperties(1, 300, 3, new WorkerProperties.S3(RAW, MEDIA, 32),
                new WorkerProperties.Ladder(List.of(1080, 720, 480, 360, 240), List.of(5000, 2800, 1400, 800, 400)),
                new WorkerProperties.Thumbnail(1280, 85), new WorkerProperties.Cmaf(4, 2),
                new WorkerProperties.Audio(128), new WorkerProperties.Encode("veryfast", 10)));
    }

    @AfterAll
    static void close() {
        s3.close();
        sqs.close();
    }

    @BeforeEach
    void queues() {
        int n = QUEUES.incrementAndGet();
        jobs = sqs.createQueue(request -> request.queueName("e2e-jobs-" + n)
                .attributes(Map.of(QueueAttributeName.VISIBILITY_TIMEOUT, String.valueOf(VISIBILITY_SEC)))).join()
                .queueUrl();
        results = sqs.createQueue(request -> request.queueName("e2e-results-" + n)).join().queueUrl();
    }

    @AfterEach
    void stopPollers() {
        pollers.forEach(JobPoller::stop);
    }

    UUID sendJob() {
        UUID video = UUID.randomUUID();
        s3.putObject(request -> request.bucket(RAW).key(JobMessage.rawKey(video)), RequestBody.fromBytes(new byte[64]));
        sqs.sendMessage(request -> request.queueUrl(jobs)
                .messageBody(JobMessageTest.body(UUID.randomUUID(), video, 1, "jpg"))).join();
        return video;
    }

    /** What WRK-03 and WRK-05 write last: meta.json (readable) and master.m3u8. */
    static void writeMarker(UUID video) {
        String meta = new StreamMeta(List.of(720, 480), 30, 1280, 720, "streams/" + video + "/master.m3u8",
                "streams/" + video + "/manifest.mpd", "thumbnails/" + video + "/1.jpg").json();
        s3.putObject(request -> request.bucket(MEDIA).key(MediaStore.streamKey(video, MediaStore.META_JSON)),
                RequestBody.fromString(meta));
        s3.putObject(request -> request.bucket(MEDIA).key(MediaStore.streamKey(video, MediaStore.MASTER_M3U8)),
                RequestBody.fromString("#EXTM3U\n"));
    }

    void consume(JobSteps steps, ResultReporter reporter) {
        JobRunner runner = new JobRunner(store, workspace -> {
            stepRuns.incrementAndGet();
            steps.run(workspace);
        }, reporter, 3, temp, meters);
        JobPoller poller = new JobPoller(sqs, jobs, runner, Duration.ofSeconds(1), Duration.ofSeconds(1), meters);
        pollers.add(poller);
        poller.start();
    }

    ResultReporter real() {
        return SqsResultReporter.toQueue(sqs, results);
    }

    boolean jobsEmpty() {
        Map<QueueAttributeName, String> attributes = sqs.getQueueAttributes(request -> request.queueUrl(jobs)
                .attributeNames(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES,
                        QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES_NOT_VISIBLE)).join().attributes();
        return "0".equals(attributes.get(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES))
                && "0".equals(attributes.get(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES_NOT_VISIBLE));
    }

    /** Every result on sparta-results, each checked against events.yaml. */
    List<JsonNode> resultsSent() {
        List<JsonNode> all = new ArrayList<>();
        List<Message> got;
        do {
            got = sqs.receiveMessage(request -> request.queueUrl(results).maxNumberOfMessages(10).waitTimeSeconds(1))
                    .join().messages();
            for (Message message : got) {
                EventContract.assertValid("processing.result", message.body());
                all.add(JSON.readTree(message.body()));
            }
        } while (!got.isEmpty());
        return all;
    }

    static String outcome(JsonNode result) {
        return result.get("outcome").stringValue() + (result.get("reason").isNull() ? ""
                : " " + result.get("reason").stringValue());
    }

    @Test
    void ac1ErrorsOnTheFirstTwoTriesAndSuccessOnTheThirdGiveOneDone() {
        UUID video = sendJob();

        consume(workspace -> {
            if (stepRuns.get() < 3) {
                throw new IOException("FFmpeg crashed");
            }
            writeMarker(video);
        }, real());

        await().atMost(30, TimeUnit.SECONDS).until(this::jobsEmpty);
        List<JsonNode> sent = resultsSent();
        assertThat(sent).extracting(SqsResultsEndToEndTest::outcome).containsExactly("DONE");
        assertThat(sent.getFirst().get("videoId").stringValue()).isEqualTo(video.toString());
        assertThat(stepRuns).hasValue(3);
        assertThat(meters.counter(JobRunner.RETRIES).count()).isEqualTo(2);
    }

    @Test
    void ac2AnErrorOnEveryTryGivesFailedInternalOnTheThirdAndTheMessageDeleted() {
        sendJob();

        consume(workspace -> {
            throw new IllegalStateException("FFmpeg crashes on this file");
        }, real());

        await().atMost(30, TimeUnit.SECONDS).until(this::jobsEmpty);
        assertThat(resultsSent()).extracting(SqsResultsEndToEndTest::outcome).containsExactly("FAILED INTERNAL");
        assertThat(stepRuns).hasValue(3);
    }

    @Test
    void ac3AVerticalVideoIsRejectedOnTheFirstReceiveWithoutRetries() {
        sendJob();

        consume(workspace -> {
            throw new JobSteps.Rejected(Reason.NOT_LANDSCAPE);
        }, real());

        await().atMost(30, TimeUnit.SECONDS).until(this::jobsEmpty);
        assertThat(resultsSent()).extracting(SqsResultsEndToEndTest::outcome)
                .containsExactly("REJECTED NOT_LANDSCAPE");
        assertThat(stepRuns).hasValue(1);
        assertThat(meters.counter(JobRunner.RETRIES).count()).isZero();
    }

    @Test
    void ac4APodKilledAfterSendingDoneSendsDoneAgainFromTheMarker() {
        UUID video = sendJob();
        ResultReporter real = real();
        AtomicInteger dones = new AtomicInteger();
        ResultReporter killedOnce = new Wrapped(real) {
            @Override
            public void done(ProcessVideo job, String metaJson) {
                real.done(job, metaJson);
                if (dones.incrementAndGet() == 1) {
                    throw new Error("the pod is killed before the delete");
                }
            }
        };

        consume(workspace -> writeMarker(video), killedOnce);

        await().atMost(30, TimeUnit.SECONDS).until(this::jobsEmpty);
        List<JsonNode> sent = resultsSent();
        assertThat(sent).extracting(SqsResultsEndToEndTest::outcome).containsExactly("DONE", "DONE");
        assertThat(sent.get(0)).as("the same result: Video's conditional publish takes it once")
                .isEqualTo(sent.get(1));
        assertThat(stepRuns).as("no work again").hasValue(1);
    }

    @Test
    void aResultSqsDoesNotAcceptLeavesTheJobHiddenUntilItsVisibilityTimeout() {
        UUID video = sendJob();
        ResultReporter real = real();
        List<Long> tries = new CopyOnWriteArrayList<>();
        ResultReporter downOnce = new Wrapped(real) {
            @Override
            public void done(ProcessVideo job, String metaJson) {
                tries.add(System.nanoTime());
                if (tries.size() == 1) {
                    throw new ResultReporter.Unsent(new IllegalStateException("sparta-results unreachable"));
                }
                real.done(job, metaJson);
            }
        };

        consume(workspace -> writeMarker(video), downOnce);

        await().atMost(30, TimeUnit.SECONDS).until(this::jobsEmpty);
        assertThat(resultsSent()).extracting(SqsResultsEndToEndTest::outcome).containsExactly("DONE");
        assertThat(tries).hasSize(2);
        assertThat(Duration.ofNanos(tries.get(1) - tries.get(0))).as("not back at once: after the visibility timeout")
                .isGreaterThanOrEqualTo(Duration.ofSeconds(VISIBILITY_SEC - 1));
        assertThat(meters.counter(JobRunner.RETRIES).count()).isZero();
    }

    /** The real result, with one call replaced by the test. */
    abstract static class Wrapped implements ResultReporter {
        private final ResultReporter real;

        Wrapped(ResultReporter real) {
            this.real = real;
        }

        @Override
        public void rejected(ProcessVideo job, Reason reason) {
            real.rejected(job, reason);
        }

        @Override
        public void failed(ProcessVideo job) {
            real.failed(job);
        }
    }
}
