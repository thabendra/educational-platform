package com.sparta.worker.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;

import com.sparta.contracts.events.ProcessVideo;
import com.sparta.contracts.events.ProcessingResult.Reason;
import com.sparta.worker.WorkerProperties;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.sqs.SqsAsyncClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

/**
 * The job rules on real S3 and SQS (LocalStack), with stand-ins for the steps (WRK-02 to WRK-05) and the result
 * (WRK-06), D79: attempts used (AC-6), the done marker (AC-3), the raw file deleted (AC-4), a whole job (AC-1, the
 * frame), a refused file (WRK-02, D88), and the temp folder always wiped.
 */
@Testcontainers
class JobRunnerTest {

    /** The same image as deploy/local/versions.env. */
    @Container
    static final LocalStackContainer AWS = new LocalStackContainer(DockerImageName.parse("localstack/localstack:4.14.0"));

    static final String RAW = "sparta-raw";
    static final String MEDIA = "sparta-media";
    static final AtomicInteger QUEUES = new AtomicInteger();

    static S3Client s3;
    static SqsAsyncClient sqs;
    static MediaStore store;

    @TempDir
    Path temp;

    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final Reports reports = new Reports();
    final AtomicInteger stepRuns = new AtomicInteger();
    final List<JobPoller> pollers = new CopyOnWriteArrayList<>();

    /** The results the runner reported: "DONE <videoId> <meta>", "REJECTED <videoId> <reason>", "FAILED <videoId>". */
    static class Reports implements ResultReporter {
        final List<String> sent = new CopyOnWriteArrayList<>();
        volatile RuntimeException fail;

        @Override
        public void done(ProcessVideo job, String metaJson) {
            if (fail != null) {
                throw fail;
            }
            sent.add("DONE " + job.videoId() + " " + metaJson);
        }

        @Override
        public void rejected(ProcessVideo job, Reason reason) {
            if (fail != null) {
                throw fail;
            }
            sent.add("REJECTED " + job.videoId() + " " + reason.value());
        }

        @Override
        public void failed(ProcessVideo job) {
            sent.add("FAILED " + job.videoId());
        }
    }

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
                new WorkerProperties.Ladder(List.of(1080, 720, 480, 360, 240)),
                new WorkerProperties.Thumbnail(1280, 85)));
    }

    @AfterAll
    static void close() {
        s3.close();
        sqs.close();
    }

    @AfterEach
    void stopPollers() {
        pollers.forEach(JobPoller::stop);
    }

    JobRunner runner(JobSteps steps) {
        return new JobRunner(store, workspace -> {
            stepRuns.incrementAndGet();
            steps.run(workspace);
        }, reports, 3, temp, meters);
    }

    static ProcessVideo job(UUID videoId) {
        return new ProcessVideo(UUID.randomUUID(), videoId, 1, JobMessage.rawKey(videoId),
                "raw/" + videoId + "/thumbnail.jpg", null);
    }

    static JobHandler.Job received(ProcessVideo job, int receiveCount) {
        return new JobHandler.Job(job, receiveCount, "message-" + receiveCount);
    }

    static byte[] putRaw(UUID videoId, int size) {
        byte[] bytes = new byte[size];
        new Random(size).nextBytes(bytes);
        s3.putObject(request -> request.bucket(RAW).key(JobMessage.rawKey(videoId)), RequestBody.fromBytes(bytes));
        return bytes;
    }

    static String meta(UUID videoId) {
        return "{\"videoId\":\"" + videoId + "\",\"durationSec\":1800}";
    }

    /** What WRK-05 writes last: meta.json and the master manifest. */
    static void writeMarker(UUID videoId) {
        s3.putObject(request -> request.bucket(MEDIA).key(MediaStore.streamKey(videoId, MediaStore.META_JSON)),
                RequestBody.fromString(meta(videoId)));
        s3.putObject(request -> request.bucket(MEDIA).key(MediaStore.streamKey(videoId, MediaStore.MASTER_M3U8)),
                RequestBody.fromString("#EXTM3U\n"));
    }

    /** The steps of a job that works: the source is the raw file, the raw is checked, the marker is written. */
    static JobSteps encodes(byte[] raw) {
        return workspace -> {
            assertThat(Files.readAllBytes(workspace.source())).isEqualTo(raw);
            assertThat(workspace.source().getParent()).isEqualTo(workspace.folder());
            workspace.checkRaw();
            writeMarker(workspace.job().videoId());
        };
    }

    double outcome(String outcome) {
        var counter = meters.find(JobRunner.JOBS).tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    long tempEntries() throws IOException {
        try (Stream<Path> entries = Files.list(temp)) {
            return entries.count();
        }
    }

    @Test
    void ac1AJobIsDownloadedWorkedOnAndReportedDoneOnceFromItsMarker() throws Exception {
        UUID video = UUID.randomUUID();
        byte[] raw = putRaw(video, 64 * 1024);

        runner(encodes(raw)).handle(received(job(video), 1));

        assertThat(reports.sent).containsExactly("DONE " + video + " " + meta(video));
        assertThat(stepRuns).hasValue(1);
        assertThat(outcome("done")).isEqualTo(1);
        assertThat(meters.find(JobRunner.STEP_TIME).tag("step", "download").timer().count()).isEqualTo(1);
        assertThat(tempEntries()).as("the job's temp folder is wiped").isZero();
    }

    @Test
    void aMultipartUploadIsDownloadedWhole() throws Exception {
        UUID video = UUID.randomUUID();
        String key = JobMessage.rawKey(video);
        byte[] raw = new byte[5 * 1024 * 1024 + 1024];                  // a 5 MiB part and a small last one
        new Random(7).nextBytes(raw);
        String upload = s3.createMultipartUpload(request -> request.bucket(RAW).key(key)).uploadId();
        String first = s3.uploadPart(request -> request.bucket(RAW).key(key).uploadId(upload).partNumber(1),
                RequestBody.fromBytes(java.util.Arrays.copyOfRange(raw, 0, 5 * 1024 * 1024))).eTag();
        String second = s3.uploadPart(request -> request.bucket(RAW).key(key).uploadId(upload).partNumber(2),
                RequestBody.fromBytes(java.util.Arrays.copyOfRange(raw, 5 * 1024 * 1024, raw.length))).eTag();
        s3.completeMultipartUpload(request -> request.bucket(RAW).key(key).uploadId(upload)
                .multipartUpload(parts -> parts.parts(CompletedPart.builder().partNumber(1).eTag(first).build(),
                        CompletedPart.builder().partNumber(2).eTag(second).build())));

        runner(encodes(raw)).handle(received(job(video), 1));

        assertThat(reports.sent).singleElement().asString().startsWith("DONE " + video);
    }

    @Test
    void ac6AReceiveAboveMaxAttemptsIsReportedFailedAtOnceWithoutWork() throws Exception {
        UUID video = UUID.randomUUID();                                // no raw file: nothing is even looked at

        runner(workspace -> { }).handle(received(job(video), 4));

        assertThat(reports.sent).containsExactly("FAILED " + video);
        assertThat(stepRuns).hasValue(0);
        assertThat(outcome("failed")).isEqualTo(1);
    }

    @Test
    void theLastAllowedReceiveStillWorks() throws Exception {
        UUID video = UUID.randomUUID();
        byte[] raw = putRaw(video, 1024);

        runner(encodes(raw)).handle(received(job(video), 3));

        assertThat(reports.sent).singleElement().asString().startsWith("DONE " + video);
    }

    @Test
    void ac3ADoneMarkerSkipsTheWorkAndReportsDoneAgainFromMetaJson() throws Exception {
        UUID video = UUID.randomUUID();                                // the raw is even gone: no work at all
        writeMarker(video);

        runner(workspace -> { }).handle(received(job(video), 2));

        assertThat(reports.sent).containsExactly("DONE " + video + " " + meta(video));
        assertThat(stepRuns).hasValue(0);
        assertThat(outcome("done_again")).isEqualTo(1);
        assertThat(tempEntries()).isZero();
    }

    @Test
    void halfAMarkerIsAnUnfinishedJobDoneAgain() throws Exception {
        UUID video = UUID.randomUUID();
        byte[] raw = putRaw(video, 1024);
        s3.putObject(request -> request.bucket(MEDIA).key(MediaStore.streamKey(video, MediaStore.META_JSON)),
                RequestBody.fromString(meta(video)));                  // meta.json without master.m3u8

        runner(encodes(raw)).handle(received(job(video), 2));

        assertThat(stepRuns).hasValue(1);
        assertThat(outcome("done")).isEqualTo(1);
    }

    @Test
    void ac4ARawFileGoneBeforeTheWorkStopsTheJobWithoutAResult() throws Exception {
        UUID video = UUID.randomUUID();

        runner(workspace -> { }).handle(received(job(video), 1));      // returns: the message is deleted

        assertThat(reports.sent).isEmpty();
        assertThat(stepRuns).hasValue(0);
        assertThat(outcome("raw_missing")).isEqualTo(1);
        assertThat(tempEntries()).isZero();
    }

    @Test
    void ac4ARawFileDeletedDuringTheEncodeStopsItBeforeTheNextRendition() throws Exception {
        UUID video = UUID.randomUUID();
        putRaw(video, 1024);
        AtomicInteger renditions = new AtomicInteger();

        runner(workspace -> {
            for (int rendition = 0; rendition < 5; rendition++) {
                workspace.checkRaw();
                renditions.incrementAndGet();
                Files.writeString(workspace.folder().resolve("r" + rendition), "segments");
                if (rendition == 1) {                                  // the vendor deletes the video
                    s3.deleteObject(request -> request.bucket(RAW).key(JobMessage.rawKey(video)));
                }
            }
        }).handle(received(job(video), 1));

        assertThat(renditions).hasValue(2);
        assertThat(reports.sent).isEmpty();
        assertThat(outcome("raw_missing")).isEqualTo(1);
        assertThat(tempEntries()).isZero();
    }

    double rejections(Reason reason) {
        var counter = meters.find(JobRunner.REJECTIONS).tag("reason", reason.value()).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void aRefusedFileIsReportedRejectedWithItsReasonOnceAndNotRetried() throws Exception {
        UUID video = UUID.randomUUID();
        putRaw(video, 1024);

        runner(workspace -> {                                          // returns: the message is deleted
            Files.writeString(workspace.folder().resolve("probe.json"), "{}");
            throw new JobSteps.Rejected(Reason.NO_AUDIO);
        }).handle(received(job(video), 1));

        assertThat(reports.sent).containsExactly("REJECTED " + video + " NO_AUDIO");
        assertThat(outcome("rejected")).isEqualTo(1);
        assertThat(outcome("retry")).isZero();
        assertThat(rejections(Reason.NO_AUDIO)).isEqualTo(1);
        assertThat(tempEntries()).as("the job's temp folder is wiped").isZero();
    }

    @Test
    void aRejectionThatCannotBeSentIsATryThatFailed() {
        UUID video = UUID.randomUUID();
        putRaw(video, 1024);
        reports.fail = new IllegalStateException("sparta-results unreachable");

        assertThatThrownBy(() -> runner(workspace -> {
            throw new JobSteps.Rejected(Reason.NOT_MP4);
        }).handle(received(job(video), 1))).isInstanceOf(IllegalStateException.class);
        assertThat(outcome("retry")).isEqualTo(1);
        assertThat(outcome("rejected")).isZero();
        assertThat(rejections(Reason.NOT_MP4)).isZero();
    }

    @Test
    void onlyTheRefusalReasonsAreRejections() {
        for (Reason reason : new Reason[] {null, Reason.INTERNAL, Reason.UNKNOWN}) {
            assertThatThrownBy(() -> new JobSteps.Rejected(reason)).isInstanceOf(IllegalArgumentException.class);
        }
        for (Reason reason : List.of(Reason.NOT_MP4, Reason.NO_VIDEO, Reason.NO_AUDIO, Reason.NOT_LANDSCAPE,
                Reason.RESOLUTION_NOT_ACCEPTED, Reason.THUMBNAIL_INVALID, Reason.THUMBNAIL_MISSING)) {
            assertThat(new JobSteps.Rejected(reason).reason()).isEqualTo(reason);
        }
    }

    @Test
    void stepsThatEndWithoutTheMarkerAreATryThatFailed() {
        UUID video = UUID.randomUUID();
        putRaw(video, 1024);

        assertThatThrownBy(() -> runner(workspace -> { }).handle(received(job(video), 1)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("done marker");
        assertThat(reports.sent).isEmpty();
        assertThat(outcome("retry")).isEqualTo(1);
    }

    @Test
    void aFailingStepIsThrownAndItsFolderWiped() throws Exception {
        UUID video = UUID.randomUUID();
        putRaw(video, 1024);

        assertThatThrownBy(() -> runner(workspace -> {
            Files.writeString(workspace.folder().resolve("half.m4s"), "x");
            throw new IOException("disk full");
        }).handle(received(job(video), 1))).isInstanceOf(IOException.class);
        assertThat(outcome("retry")).isEqualTo(1);
        assertThat(tempEntries()).isZero();
    }

    @Test
    void aStopInterruptsTheStepsWipesTheFolderAndIsNoFailedTry() throws Exception {
        UUID video = UUID.randomUUID();
        putRaw(video, 1024);

        assertThatThrownBy(() -> runner(workspace -> {
            throw new InterruptedException("the pod stops");
        }).handle(received(job(video), 1))).isInstanceOf(InterruptedException.class);
        assertThat(outcome("retry")).isZero();
        assertThat(tempEntries()).isZero();
    }

    @Test
    void aResultThatCannotBeSentIsATryThatFailed() {
        UUID video = UUID.randomUUID();
        byte[] raw = putRaw(video, 1024);
        reports.fail = new IllegalStateException("sparta-results unreachable");

        assertThatThrownBy(() -> runner(encodes(raw)).handle(received(job(video), 1)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(outcome("retry")).isEqualTo(1);
    }

    @Test
    void aFolderLeftByACrashedJobIsWipedBeforeTheNextJob() throws Exception {
        Path left = Files.createDirectories(temp.resolve(JobRunner.FOLDER_PREFIX + "crashed-1").resolve("renditions"));
        Files.writeString(left.resolve("720p.m4s"), "half an encode");
        Files.writeString(temp.resolve("not-a-job.txt"), "kept");
        UUID video = UUID.randomUUID();
        byte[] raw = putRaw(video, 1024);

        runner(encodes(raw)).handle(received(job(video), 1));

        try (Stream<Path> entries = Files.list(temp)) {
            assertThat(entries.map(path -> path.getFileName().toString())).containsExactly("not-a-job.txt");
        }
    }

    // ── With the consumer: a message on a real queue ────────────────────────────────────────────────────────

    String queue() {
        return sqs.createQueue(request -> request.queueName("runner-jobs-" + QUEUES.incrementAndGet())
                .attributes(Map.of(QueueAttributeName.VISIBILITY_TIMEOUT, "30"))).join().queueUrl();
    }

    void consume(String queueUrl, JobRunner runner) {
        JobPoller poller = new JobPoller(sqs, queueUrl, runner, Duration.ofSeconds(10), Duration.ofSeconds(1),
                meters);
        pollers.add(poller);
        poller.start();
    }

    static boolean empty(String queueUrl) {
        Map<QueueAttributeName, String> attributes = sqs.getQueueAttributes(request -> request.queueUrl(queueUrl)
                .attributeNames(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES,
                        QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES_NOT_VISIBLE)).join().attributes();
        return "0".equals(attributes.get(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES))
                && "0".equals(attributes.get(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES_NOT_VISIBLE));
    }

    @Test
    void ac1OneDoneResultAndTheMessageDeleted() {
        String queue = queue();
        UUID video = UUID.randomUUID();
        byte[] raw = putRaw(video, 4096);
        sqs.sendMessage(request -> request.queueUrl(queue)
                .messageBody(JobMessageTest.body(UUID.randomUUID(), video, 1, "jpg"))).join();

        consume(queue, runner(encodes(raw)));

        await().atMost(15, TimeUnit.SECONDS).until(() -> empty(queue));
        assertThat(reports.sent).containsExactly("DONE " + video + " " + meta(video));
    }

    @Test
    void ac6TheFourthReceiveIsReportedFailedWithoutWork() {
        String queue = queue();
        UUID video = UUID.randomUUID();
        putRaw(video, 1024);
        sqs.sendMessage(request -> request.queueUrl(queue)
                .messageBody(JobMessageTest.body(UUID.randomUUID(), video, 1, "jpg"))).join();

        consume(queue, runner(workspace -> {
            throw new IllegalStateException("FFmpeg crashes on this file");
        }));

        // Tries 1 to 3 fail and come back at once (visibility 0); the 4th receive reports FAILED and deletes it.
        await().atMost(20, TimeUnit.SECONDS).until(() -> empty(queue));
        assertThat(stepRuns).hasValue(3);
        assertThat(reports.sent).containsExactly("FAILED " + video);
    }

    @Test
    void aRefusedFileIsWorkedOnOnceAndItsMessageDeleted() {
        String queue = queue();
        UUID video = UUID.randomUUID();
        putRaw(video, 1024);
        sqs.sendMessage(request -> request.queueUrl(queue)
                .messageBody(JobMessageTest.body(UUID.randomUUID(), video, 1, "jpg"))).join();

        consume(queue, runner(workspace -> {
            throw new JobSteps.Rejected(Reason.NOT_LANDSCAPE);
        }));

        await().atMost(15, TimeUnit.SECONDS).until(() -> empty(queue));
        assertThat(stepRuns).hasValue(1);
        assertThat(reports.sent).containsExactly("REJECTED " + video + " NOT_LANDSCAPE");
    }
}
