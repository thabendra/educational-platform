package com.sparta.worker.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.async.AsyncResponseTransformer;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.transfer.s3.S3TransferManager;

/**
 * The stream upload on real S3 (LocalStack), with the CRT client as the Worker builds it: AC-1 (900 segments, timed),
 * AC-2 (the final files last, master.m3u8 the very last), AC-3 (1 PUT in 10 refused, through {@link S3FaultProxy}), a
 * file that still fails, a try again, the metrics.
 */
@Testcontainers
class StreamUploaderTest {

    /** The same image as deploy/local/versions.env. */
    @Container
    static final LocalStackContainer AWS =
            new LocalStackContainer(DockerImageName.parse("localstack/localstack:4.14.0"));

    static final String MEDIA = "sparta-media";
    /** The spec's budget is 4,500 segments in 60 s on a worker node; 900 must fit in it on any test machine. */
    static final Duration AC1_BUDGET = Duration.ofSeconds(60);

    static S3AsyncClient direct;

    @TempDir
    Path temp;

    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final List<AutoCloseable> opened = new ArrayList<>();

    static AwsCredentialsProvider credentials() {
        return StaticCredentialsProvider.create(AwsBasicCredentials.create(AWS.getAccessKey(), AWS.getSecretKey()));
    }

    static S3AsyncClient crt(String endpoint) {
        return TransferConfiguration.crtClient(credentials(), () -> Region.of(AWS.getRegion()), 32, endpoint, true)
                .build();
    }

    /**
     * The transfers straight to LocalStack, on {@link #direct}. One CRT client for the whole class, as the Worker
     * has one for its whole life: a CRT client built and closed for every test crashed the test JVM in native code
     * once on CI (SIGSEGV in libaws-crt-jni). Only the proxy tests need clients of their own.
     */
    static S3TransferManager directTransfers;

    @BeforeAll
    static void bucket() {
        direct = crt(AWS.getEndpoint().toString());
        directTransfers = new TransferConfiguration().streamTransferManager(direct);
        direct.createBucket(request -> request.bucket(MEDIA)).join();
    }

    @AfterAll
    static void closeDirect() {
        directTransfers.close();
        direct.close();
    }

    @AfterEach
    void closeOpened() throws Exception {
        for (AutoCloseable closeable : opened.reversed()) {
            closeable.close();
        }
    }

    /** An uploader to {@code endpoint}: LocalStack on the class's client, or a proxy in front of it on its own. */
    StreamUploader uploader(String endpoint) {
        if (endpoint.equals(AWS.getEndpoint().toString())) {
            return new StreamUploader(directTransfers, MEDIA, meters);
        }
        S3AsyncClient client = crt(endpoint);
        S3TransferManager transfers = new TransferConfiguration().streamTransferManager(client);
        opened.add(client);
        opened.add(transfers);
        return new StreamUploader(transfers, MEDIA, meters);
    }

    S3FaultProxy proxy(int refuseEvery) throws IOException {
        S3FaultProxy proxy = new S3FaultProxy(AWS.getEndpoint(), refuseEvery);
        opened.add(proxy);
        return proxy;
    }

    /** A rendition folder: init.mp4, {@code segments} segments, index.m3u8. */
    Path rendition(String name, int segments, int segmentBytes) throws IOException {
        Path folder = Files.createDirectories(temp.resolve(name));
        Files.write(folder.resolve("init.mp4"), new byte[512]);
        for (int n = 1; n <= segments; n++) {
            Files.write(folder.resolve("seg_%05d.m4s".formatted(n)), new byte[segmentBytes]);
        }
        Files.writeString(folder.resolve("index.m3u8"), "#EXTM3U\n");
        return folder;
    }

    /** meta.json, manifest.mpd and master.m3u8 in the job folder. */
    Path finals(String version) throws IOException {
        Files.writeString(temp.resolve("meta.json"), "{\"version\":\"" + version + "\"}");
        Files.writeString(temp.resolve("manifest.mpd"), "<MPD/>");
        Files.writeString(temp.resolve("master.m3u8"), "#EXTM3U\n");
        return temp;
    }

    static List<S3Object> listed(UUID videoId) {
        List<S3Object> objects = new ArrayList<>();
        direct.listObjectsV2Paginator(request -> request.bucket(MEDIA).prefix("streams/" + videoId + "/"))
                .contents().subscribe(objects::add).join();
        return objects;
    }

    static HeadObjectResponse head(String key) {
        return direct.headObject(request -> request.bucket(MEDIA).key(key)).join();
    }

    static String text(String key) {
        return direct.getObject(request -> request.bucket(MEDIA).key(key),
                AsyncResponseTransformer.toBytes()).join()
                .asString(StandardCharsets.UTF_8);
    }

    @Test
    void ac1NineHundredSegmentsAreAllUploadedWithTheirHeadersInTime() throws Exception {
        UUID videoId = UUID.randomUUID();
        Path folder = rendition("v720", 900, 16 * 1024);
        Path finals = finals("1");
        StreamUploader uploader = uploader(AWS.getEndpoint().toString());

        long started = System.nanoTime();
        try (StreamUploader.Upload upload = uploader.start(videoId)) {
            upload.folder(folder);
            upload.finish(finals);
        }
        Duration took = Duration.ofNanos(System.nanoTime() - started);

        System.out.printf("AC-1: 902 rendition files + 3 final files in %d ms%n", took.toMillis());
        assertThat(took).as("AC-1 timing").isLessThan(AC1_BUDGET);
        List<S3Object> objects = listed(videoId);
        assertThat(objects).hasSize(905);
        List<CompletableFuture<HeadObjectResponse>> heads = objects.stream()
                .map(object -> direct.headObject(request -> request.bucket(MEDIA).key(object.key()))).toList();
        for (int n = 0; n < objects.size(); n++) {
            String key = objects.get(n).key();
            HeadObjectResponse head = heads.get(n).join();
            assertThat(head.contentType()).as(key).isEqualTo(ObjectHeaders.contentType(Path.of(key)));
            assertThat(head.cacheControl()).as(key).isEqualTo("public, max-age=31536000, immutable");
        }
        assertThat(head("streams/" + videoId + "/v720/seg_00900.m4s").contentLength()).isEqualTo(16 * 1024);
        assertThat(head("streams/" + videoId + "/manifest.mpd").contentType()).isEqualTo("application/dash+xml");
        assertThat(head("streams/" + videoId + "/meta.json").contentType()).isEqualTo("application/json");
    }

    @Test
    void ac2TheFinalFilesAreWrittenLastAndMasterM3u8IsTheVeryLast() throws Exception {
        UUID videoId = UUID.randomUUID();
        Path v1080 = rendition("v1080", 40, 256);
        Path v720 = rendition("v720", 40, 256);
        Path audio = rendition("audio", 40, 64);
        Path finals = finals("1");
        S3FaultProxy proxy = proxy(0);
        StreamUploader uploader = uploader(proxy.endpoint());

        try (StreamUploader.Upload upload = uploader.start(videoId)) {
            upload.folder(v1080);
            upload.folder(v720);
            upload.folder(audio);
            upload.finish(finals);
        }

        List<String> written = proxy.written();
        String root = "/" + MEDIA + "/streams/" + videoId + "/";
        assertThat(written).hasSize(3 * 42 + 3);
        assertThat(written.subList(written.size() - 3, written.size()))
                .containsExactly(root + "meta.json", root + "manifest.mpd", root + "master.m3u8");
        assertThat(written.subList(0, written.size() - 3)).allMatch(path -> path.startsWith(root + "v1080/")
                || path.startsWith(root + "v720/") || path.startsWith(root + "audio/"));
    }

    @Test
    void ac3OnePutInTenRefusedIsRetriedAndNoFileIsMissing() throws Exception {
        UUID videoId = UUID.randomUUID();
        Path v480 = rendition("v480", 100, 1024);
        Path v360 = rendition("v360", 100, 1024);
        Path finals = finals("1");
        S3FaultProxy proxy = proxy(10);
        StreamUploader uploader = uploader(proxy.endpoint());

        try (StreamUploader.Upload upload = uploader.start(videoId)) {
            upload.folder(v480);
            upload.folder(v360);
            upload.finish(finals);
        }

        // 207 files: every 10th PUT is refused unless it is the retry of a key refused before, so about 1 in 10.
        assertThat(proxy.refused()).as("PUTs answered 503 SlowDown").isGreaterThanOrEqualTo(10);
        assertThat(listed(videoId)).hasSize(2 * 102 + 3);
        assertThat(head("streams/" + videoId + "/v360/seg_00100.m4s").contentLength()).isEqualTo(1024);
        List<String> written = proxy.written();
        assertThat(written.getLast()).endsWith("/master.m3u8");
    }

    @Test
    void aFileThatStillFailsFailsTheTryAndNoFinalFileIsWritten() throws Exception {
        UUID videoId = UUID.randomUUID();
        Path v240 = rendition("v240", 10, 128);
        Path finals = finals("1");
        S3FaultProxy proxy = proxy(0);
        proxy.refuseAlways("/" + MEDIA + "/streams/" + videoId + "/v240/seg_00007.m4s");
        StreamUploader uploader = uploader(proxy.endpoint());

        try (StreamUploader.Upload upload = uploader.start(videoId)) {
            upload.folder(v240);
            assertThatThrownBy(() -> upload.finish(finals)).isInstanceOf(IOException.class)
                    .hasMessage("stream upload of v240: 1 files failed after their retries, first seg_00007.m4s");
        }

        assertThat(listed(videoId)).extracting(S3Object::key).hasSize(11)
                .noneMatch(key -> key.endsWith("meta.json") || key.endsWith("master.m3u8")
                        || key.endsWith("manifest.mpd"));
    }

    @Test
    void aFileOfAnotherKindFailsTheTryAndNoFinalFileIsWritten() throws Exception {
        UUID videoId = UUID.randomUUID();
        Path v240 = rendition("v240", 3, 128);
        Files.writeString(v240.resolve("ffmpeg2pass-0.log"), "left by the encoder");
        Path finals = finals("1");
        StreamUploader uploader = uploader(AWS.getEndpoint().toString());

        try (StreamUploader.Upload upload = uploader.start(videoId)) {
            upload.folder(v240);
            assertThatThrownBy(() -> upload.finish(finals)).isInstanceOf(IOException.class)
                    .hasMessage("stream upload of v240 failed").hasRootCauseInstanceOf(IllegalArgumentException.class);
        }

        assertThat(listed(videoId)).extracting(S3Object::key).noneMatch(key -> key.endsWith("master.m3u8"));
    }

    @Test
    void aMissingFinalFileFailsBeforeTheDoneMarker() throws Exception {
        UUID videoId = UUID.randomUUID();
        Path v240 = rendition("v240", 2, 128);
        Path finals = finals("1");
        Files.delete(finals.resolve("manifest.mpd"));
        StreamUploader uploader = uploader(AWS.getEndpoint().toString());

        try (StreamUploader.Upload upload = uploader.start(videoId)) {
            upload.folder(v240);
            assertThatThrownBy(() -> upload.finish(finals)).isInstanceOf(IOException.class)
                    .hasMessage("final stream file missing: manifest.mpd");
        }

        assertThat(listed(videoId)).extracting(S3Object::key).contains("streams/" + videoId + "/meta.json")
                .noneMatch(key -> key.endsWith("master.m3u8"));
    }

    @Test
    void aTryAgainOverwritesTheSameKeys() throws Exception {
        UUID videoId = UUID.randomUUID();
        StreamUploader uploader = uploader(AWS.getEndpoint().toString());
        Path v240 = rendition("v240", 3, 128);
        try (StreamUploader.Upload upload = uploader.start(videoId)) {
            upload.folder(v240);
            upload.finish(finals("first"));
        }

        try (StreamUploader.Upload upload = uploader.start(videoId)) {
            upload.folder(v240);
            upload.finish(finals("second"));
        }

        assertThat(listed(videoId)).hasSize(5 + 3);
        assertThat(text("streams/" + videoId + "/meta.json")).isEqualTo("{\"version\":\"second\"}");
    }

    @Test
    void theStepTimeAndTheObjectsAreCounted() throws Exception {
        StreamUploader uploader = uploader(AWS.getEndpoint().toString());
        Path v240 = rendition("v240", 7, 128);
        try (StreamUploader.Upload upload = uploader.start(UUID.randomUUID())) {
            upload.folder(v240);
            upload.finish(finals("1"));
        }

        assertThat(meters.get(StreamUploader.STEP_TIME).tag("step", "upload").timer().count()).isEqualTo(1);
        assertThat(meters.get(StreamUploader.OBJECTS).counter().count()).isEqualTo(9 + 3);
    }

    @Test
    void anUploadThatHasEndedTakesNoMoreFolders() throws Exception {
        StreamUploader uploader = uploader(AWS.getEndpoint().toString());
        Path v240 = rendition("v240", 1, 128);
        StreamUploader.Upload upload = uploader.start(UUID.randomUUID());
        upload.folder(v240);
        upload.close();

        assertThatThrownBy(() -> upload.folder(v240)).isInstanceOf(IllegalStateException.class)
                .hasMessageEndingWith("has ended");
        assertThatThrownBy(() -> upload.finish(temp)).isInstanceOf(IllegalStateException.class);
        assertThat(meters.get(StreamUploader.STEP_TIME).timer().count()).as("no upload step time").isZero();
    }
}
