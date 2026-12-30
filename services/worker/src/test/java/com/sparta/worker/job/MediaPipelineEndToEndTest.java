package com.sparta.worker.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;

import com.sparta.contracts.test.EventContract;
import com.sparta.worker.WorkerProperties;
import com.sparta.worker.encode.Encoder;
import com.sparta.worker.encode.Ffmpeg;
import com.sparta.worker.encode.FfmpegContainer;
import com.sparta.worker.probe.ContainerProbe;
import com.sparta.worker.thumbnail.Thumbnail;
import com.sparta.worker.thumbnail.ThumbnailImage;
import com.sparta.worker.upload.StreamUploader;
import com.sparta.worker.upload.TestTransfers;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.sqs.SqsAsyncClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import software.amazon.awssdk.transfer.s3.S3TransferManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The whole job through {@link MediaPipeline} (WRK-03 step 3, D124): a job on a real sparta-jobs queue (LocalStack),
 * the raw file and its thumbnail in a real sparta-raw, FFprobe and FFmpeg of the Worker's image, the CMAF upload to a
 * real sparta-media and the real result on sparta-results. A 720p clip ends DONE with its stream files; a file the
 * probe refuses ends REJECTED with nothing uploaded; a raw file deleted while it encodes ends without a result.
 */
@Testcontainers
class MediaPipelineEndToEndTest {

    /** The same image as deploy/local/versions.env. */
    @Container
    static final LocalStackContainer AWS = new LocalStackContainer(DockerImageName.parse("localstack/localstack:4.14.0"));

    static final String RAW = "sparta-raw";
    static final String MEDIA = "sparta-media";
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final AtomicInteger QUEUES = new AtomicInteger();
    static final WorkerProperties SETTINGS = new WorkerProperties(1, 300, 3,
            new WorkerProperties.S3(RAW, MEDIA, 32),
            new WorkerProperties.Ladder(List.of(1080, 720, 480, 360, 240), List.of(5000, 2800, 1400, 800, 400)),
            new WorkerProperties.Thumbnail(1280, 85), new WorkerProperties.Cmaf(4, 2),
            new WorkerProperties.Audio(128), new WorkerProperties.Encode("veryfast", 10));

    static FfmpegContainer ffmpeg;
    static S3Client s3;
    static S3AsyncClient crt;
    static S3TransferManager transfers;
    static SqsAsyncClient sqs;
    static MediaStore store;

    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final List<JobPoller> pollers = new ArrayList<>();
    String jobs;
    String results;

    @BeforeAll
    static void start() throws Exception {
        ffmpeg = new FfmpegContainer();
        var credentials = StaticCredentialsProvider.create(
                AwsBasicCredentials.create(AWS.getAccessKey(), AWS.getSecretKey()));
        s3 = S3Client.builder().endpointOverride(AWS.getEndpoint()).region(Region.of(AWS.getRegion()))
                .credentialsProvider(credentials).forcePathStyle(true).build();
        sqs = SqsAsyncClient.builder().endpointOverride(AWS.getEndpoint()).region(Region.of(AWS.getRegion()))
                .credentialsProvider(credentials).build();
        crt = TestTransfers.crt(credentials, Region.of(AWS.getRegion()), AWS.getEndpoint().toString());
        transfers = TestTransfers.manager(crt);
        s3.createBucket(request -> request.bucket(RAW));
        s3.createBucket(request -> request.bucket(MEDIA));
        store = new MediaStore(s3, SETTINGS);

        ffmpeg.shell("mkdir -p /work/clips && ffmpeg -v error -f lavfi -i testsrc2=size=1280x720:rate=30:duration=6 "
                + "-f lavfi -i sine=duration=6 -c:v libx264 -preset ultrafast -pix_fmt yuv420p -c:a aac -shortest "
                + "/work/clips/720.mp4 && ffmpeg -v error -f lavfi -i testsrc2=size=720x1280:rate=30:duration=2 "
                + "-f lavfi -i sine=duration=2 -c:v libx264 -preset ultrafast -pix_fmt yuv420p -c:a aac -shortest "
                + "/work/clips/vertical.mp4");
    }

    @AfterAll
    static void close() throws IOException {
        transfers.close();
        crt.close();
        s3.close();
        sqs.close();
        ffmpeg.close();
    }

    @BeforeEach
    void queues() {
        int n = QUEUES.incrementAndGet();
        jobs = sqs.createQueue(request -> request.queueName("pipeline-jobs-" + n)
                .attributes(Map.of(QueueAttributeName.VISIBILITY_TIMEOUT, "30"))).join().queueUrl();
        results = sqs.createQueue(request -> request.queueName("pipeline-results-" + n)).join().queueUrl();
    }

    @AfterEach
    void stopPollers() {
        pollers.forEach(JobPoller::stop);
    }

    @Test
    void a720pJobEndsDone_withEveryStreamFileInSpartaMedia() throws Exception {
        UUID video = sendJob("720");

        consume(ffmpeg.launcher());

        JsonNode result = theOneResult();
        assertThat(result.get("outcome").stringValue()).isEqualTo("DONE");
        assertThat(result.get("videoId").stringValue()).isEqualTo(video.toString());
        assertThat(result.get("qualities").valueStream().map(JsonNode::intValue).toList())
                .containsExactly(720, 480, 360, 240);
        assertThat(result.get("durationSec").intValue()).isEqualTo(6);
        assertThat(result.get("hlsManifestKey").stringValue()).isEqualTo("streams/" + video + "/master.m3u8");
        assertThat(result.get("dashManifestKey").stringValue()).isEqualTo("streams/" + video + "/manifest.mpd");
        assertThat(result.get("thumbnailKey").stringValue()).isEqualTo("thumbnails/" + video + "/1.jpg");

        List<String> keys = keys("streams/" + video + "/");
        String streams = "streams/" + video + "/";
        assertThat(keys).contains(streams + "master.m3u8", streams + "manifest.mpd", streams + "meta.json");
        for (String folder : List.of("v720", "v480", "v360", "v240", "audio")) {
            assertThat(keys).contains(streams + folder + "/init.mp4", streams + folder + "/index.m3u8",
                    streams + folder + "/seg_00001.m4s", streams + folder + "/seg_00002.m4s");
        }
        assertThat(keys).noneMatch(key -> key.contains("v1080") || key.endsWith(".mpd") && key.contains("/v"));
        assertThat(s3.headObject(request -> request.bucket(MEDIA).key(streams + "master.m3u8")).contentType())
                .isEqualTo("application/vnd.apple.mpegurl");
        assertThat(keys("thumbnails/" + video + "/")).containsExactly("thumbnails/" + video + "/1.jpg");
    }

    @Test
    void aFileTheProbeRefusesEndsRejected_andNothingIsUploaded() throws Exception {
        UUID video = sendJob("vertical");

        consume(ffmpeg.launcher());

        JsonNode result = theOneResult();
        assertThat(result.get("outcome").stringValue()).isEqualTo("REJECTED");
        assertThat(result.get("reason").stringValue()).isEqualTo("NOT_LANDSCAPE");
        assertThat(keys("streams/" + video + "/")).isEmpty();
    }

    /**
     * WRK-01's raw check before each rendition: deleted while the audio encodes, no video rendition is started and
     * there is no done marker and no result. The audio folder may already be uploaded: the vendor's delete removes the
     * video's files in Video (FR-PR-03), not the Worker.
     */
    @Test
    void aRawFileDeletedWhileItEncodesEndsTheJobWithoutAResult() throws Exception {
        UUID video = sendJob("720");
        AtomicInteger runs = new AtomicInteger();
        Ffmpeg.Launcher deletesTheRawFileFirst = (command, folder) -> {
            if (runs.incrementAndGet() == 1) {
                s3.deleteObject(request -> request.bucket(RAW).key(JobMessage.rawKey(video)));
            }
            return ffmpeg.launcher().start(command, folder);
        };

        consume(deletesTheRawFileFirst);

        await().atMost(90, TimeUnit.SECONDS).until(this::jobsEmpty);
        assertThat(resultsSent()).isEmpty();
        assertThat(runs).hasValue(1);
        assertThat(keys("streams/" + video + "/")).noneMatch(key -> key.endsWith("/master.m3u8")
                || key.endsWith("/meta.json") || key.endsWith("/manifest.mpd") || key.contains("/v"));
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    UUID sendJob(String clip) throws IOException {
        UUID video = UUID.randomUUID();
        s3.putObject(request -> request.bucket(RAW).key(JobMessage.rawKey(video)),
                RequestBody.fromFile(ffmpeg.folder.resolve("clips/" + clip + ".mp4")));
        s3.putObject(request -> request.bucket(RAW).key("raw/" + video + "/thumbnail.jpg"),
                RequestBody.fromBytes(cardImage()));
        sqs.sendMessage(request -> request.queueUrl(jobs)
                .messageBody(JobMessageTest.body(UUID.randomUUID(), video, 1, "jpg"))).join();
        return video;
    }

    /** The real pipeline; the job folders under the container's mounted folder, so FFmpeg there sees them. */
    void consume(Ffmpeg.Launcher launcher) {
        Encoder encoder = FfmpegContainer.encoder(launcher, SETTINGS, meters);
        MediaPipeline pipeline = new MediaPipeline(new Thumbnail(store, new ThumbnailImage(SETTINGS), 5_000_000),
                ContainerProbe.of(ffmpeg, SETTINGS), encoder, new StreamUploader(transfers, SETTINGS, meters));
        JobRunner runner = new JobRunner(store, pipeline, SqsResultReporter.toQueue(sqs, results), 3,
                ffmpeg.folder, meters);
        JobPoller poller = new JobPoller(sqs, jobs, runner, Duration.ofSeconds(5), Duration.ofSeconds(1), meters);
        pollers.add(poller);
        poller.start();
    }

    JsonNode theOneResult() {
        await().atMost(120, TimeUnit.SECONDS).until(this::jobsEmpty);
        List<JsonNode> sent = resultsSent();
        assertThat(sent).hasSize(1);
        return sent.getFirst();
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

    List<String> keys(String prefix) {
        return s3.listObjectsV2Paginator(request -> request.bucket(MEDIA).prefix(prefix)).contents().stream()
                .map(S3Object::key).toList();
    }

    static byte[] cardImage() throws IOException {
        BufferedImage image = new BufferedImage(640, 360, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        graphics.setColor(Color.ORANGE);
        graphics.fillRect(0, 0, 640, 360);
        graphics.dispose();
        ByteArrayOutputStream jpg = new ByteArrayOutputStream();
        ImageIO.write(image, "jpg", jpg);
        return jpg.toByteArray();
    }
}
