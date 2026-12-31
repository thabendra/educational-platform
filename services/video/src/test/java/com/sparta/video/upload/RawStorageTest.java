package com.sparta.video.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.video.TestAws;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/** The raw upload's S3 calls on LocalStack (VID-02): start, abort, the thumbnail's presigned PUT, S3 down. */
@Testcontainers
class RawStorageTest {

    @Container
    static LocalStackContainer aws = TestAws.create();

    static final RawS3.Settings SETTINGS = new RawS3.Settings(TestAws.RAW_BUCKET, 2_000, 2, 10_000);

    static S3Client s3;
    static S3Presigner presigner;
    static RawStorage storage;

    @BeforeAll
    static void bucket() {
        s3 = RawS3.limit(S3Client.builder().endpointOverride(aws.getEndpoint()).region(Region.of(aws.getRegion()))
                .forcePathStyle(true).credentialsProvider(credentials()), SETTINGS).build();
        s3.createBucket(b -> b.bucket(TestAws.RAW_BUCKET));
        presigner = S3Presigner.builder().endpointOverride(aws.getEndpoint()).region(Region.of(aws.getRegion()))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .credentialsProvider(credentials()).build();
        storage = new RawStorage(s3, presigner, SETTINGS, UploadPropertiesTest.defaults());
    }

    @AfterAll
    static void close() {
        s3.close();
        presigner.close();
    }

    static StaticCredentialsProvider credentials() {
        return StaticCredentialsProvider.create(AwsBasicCredentials.create(aws.getAccessKey(), aws.getSecretKey()));
    }

    private static boolean open(UUID videoId, String uploadId) {
        return s3.listMultipartUploads(r -> r.bucket(TestAws.RAW_BUCKET).prefix("raw/" + videoId + "/")).uploads()
                .stream().anyMatch(u -> u.uploadId().equals(uploadId) && u.key().equals(RawStorage.sourceKey(videoId)));
    }

    @Test
    void startOpensAMultipartUploadOfTheSourceAndAbortEndsIt() {
        UUID videoId = UUID.randomUUID();
        String uploadId = storage.start(videoId);
        assertThat(uploadId).isNotBlank();
        assertThat(open(videoId, uploadId)).isTrue();

        assertThat(storage.abort(videoId, uploadId)).isTrue();
        assertThat(open(videoId, uploadId)).isFalse();
        assertThat(storage.abort(videoId, uploadId)).as("an upload S3 doesn't know is gone too").isTrue();
    }

    @Test
    void theThumbnailsPresignedPutStoresItWithItsTypeAndSize() throws Exception {
        UUID videoId = UUID.randomUUID();
        RawStorage.PresignedPut put = storage.thumbnailPut(videoId, "image/png", "png", 4);
        assertThat(put.expiresInSec()).isEqualTo(900);
        assertThat(put.headers()).containsExactlyEntriesOf(java.util.Map.of("Content-Type", "image/png"));
        assertThat(put.url()).contains("/" + TestAws.RAW_BUCKET + "/raw/" + videoId + "/thumbnail.png")
                .contains("X-Amz-Expires=900")
                .contains("X-Amz-SignedHeaders=content-length%3Bcontent-type%3Bhost");   // the size and type signed
        assertThat(put.toString()).doesNotContain("X-Amz").contains("<hidden>");

        HttpResponse<String> reply = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(put.url()))
                .header("Content-Type", "image/png").PUT(HttpRequest.BodyPublishers.ofByteArray(new byte[] {1, 2, 3,
                        4})).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(reply.statusCode()).isEqualTo(200);
        var stored = s3.headObject(r -> r.bucket(TestAws.RAW_BUCKET).key(RawStorage.thumbnailKey(videoId, "png")));
        assertThat(stored.contentType()).isEqualTo("image/png");
        assertThat(stored.contentLength()).isEqualTo(4);
    }

    @Test
    void completeJoinsThePartsIntoSourceMp4_andSourceSizeFindsIt() {
        UUID videoId = UUID.randomUUID();
        String uploadId = storage.start(videoId);
        byte[] first = new byte[5 * 1024 * 1024];
        byte[] last = new byte[1000];
        String e1 = s3.uploadPart(r -> r.bucket(TestAws.RAW_BUCKET).key(RawStorage.sourceKey(videoId))
                .uploadId(uploadId).partNumber(1), software.amazon.awssdk.core.sync.RequestBody.fromBytes(first))
                .eTag();
        String e2 = s3.uploadPart(r -> r.bucket(TestAws.RAW_BUCKET).key(RawStorage.sourceKey(videoId))
                .uploadId(uploadId).partNumber(2), software.amazon.awssdk.core.sync.RequestBody.fromBytes(last))
                .eTag();
        var stored = storage.storedParts(videoId, uploadId);
        assertThat(stored).extracting(RawStorage.StoredPart::partNumber).containsExactly(1, 2);
        assertThat(stored).extracting(RawStorage.StoredPart::etag).containsExactly(e1, e2);
        assertThat(storage.sourceSize(videoId)).as("not joined yet").isEqualTo(-1);

        storage.complete(videoId, uploadId, stored);
        assertThat(storage.sourceSize(videoId)).isEqualTo(first.length + last.length);
        assertThat(open(videoId, uploadId)).isFalse();
        assertThatThrownBy(() -> storage.complete(videoId, uploadId, stored))
                .isInstanceOfSatisfying(SpartaException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.UPLOAD_NOT_FOUND));
        assertThatThrownBy(() -> storage.storedParts(videoId, uploadId))
                .isInstanceOfSatisfying(SpartaException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.UPLOAD_NOT_FOUND));
    }

    @Test
    void s3DownIsServiceUnavailableWithinTheLimits() {
        // A port nobody listens on: each attempt fails at once; 2 attempts, then 503.
        try (S3Client down = RawS3.limit(S3Client.builder().endpointOverride(URI.create("http://127.0.0.1:1"))
                .region(Region.EU_WEST_1).forcePathStyle(true).credentialsProvider(credentials()), SETTINGS)
                .build()) {
            RawStorage broken = new RawStorage(down, presigner, SETTINGS, UploadPropertiesTest.defaults());
            long started = System.nanoTime();
            assertThatThrownBy(() -> broken.start(UUID.randomUUID())).isInstanceOfSatisfying(SpartaException.class,
                    e -> assertThat(e.code()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE));
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
            assertThat(broken.abort(UUID.randomUUID(), "x")).as("logged, not thrown").isFalse();
        }
    }

    @Test
    void cancelsAbortHasThreeAttempts_andTheThumbnailGoes() throws Exception {
        java.util.concurrent.atomic.AtomicInteger attempts = new java.util.concurrent.atomic.AtomicInteger();
        var counting = new software.amazon.awssdk.core.interceptor.ExecutionInterceptor() {
            @Override
            public void beforeTransmission(software.amazon.awssdk.core.interceptor.Context.BeforeTransmission context,
                    software.amazon.awssdk.core.interceptor.ExecutionAttributes attributes) {
                attempts.incrementAndGet();
            }
        };
        try (S3Client down = RawS3.limit(S3Client.builder().endpointOverride(URI.create("http://127.0.0.1:1"))
                .region(Region.EU_WEST_1).forcePathStyle(true).credentialsProvider(credentials())
                .overrideConfiguration(o -> o.addExecutionInterceptor(counting)), SETTINGS).build()) {
            RawStorage broken = new RawStorage(down, presigner, SETTINGS, UploadPropertiesTest.defaults());
            assertThat(broken.abort(UUID.randomUUID(), "x")).isFalse();
            assertThat(attempts.get()).as("D139 a").isEqualTo(RawStorage.ABORT_ATTEMPTS);
            attempts.set(0);
            assertThat(broken.deleteThumbnail(UUID.randomUUID(), "jpg")).as("logged, not thrown").isFalse();
            assertThat(attempts.get()).as("other calls keep max-attempts").isEqualTo(SETTINGS.maxAttempts());
        }

        UUID videoId = UUID.randomUUID();
        s3.putObject(r -> r.bucket(TestAws.RAW_BUCKET).key(RawStorage.thumbnailKey(videoId, "png")),
                software.amazon.awssdk.core.sync.RequestBody.fromBytes(new byte[10]));
        assertThat(storage.deleteThumbnail(videoId, "png")).isTrue();
        assertThat(s3.listObjectsV2(r -> r.bucket(TestAws.RAW_BUCKET).prefix("raw/" + videoId)).contents()).isEmpty();
        assertThat(storage.deleteThumbnail(videoId, "png")).as("never there: also gone").isTrue();
    }

    @Test
    void aFailedVideosRawFilesGo_byTheirKeys() {   // VID-07, D145 a
        UUID videoId = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        for (String key : java.util.List.of(RawStorage.sourceKey(videoId), RawStorage.thumbnailKey(videoId, "png"),
                RawStorage.sourceKey(other))) {
            s3.putObject(r -> r.bucket(TestAws.RAW_BUCKET).key(key),
                    software.amazon.awssdk.core.sync.RequestBody.fromBytes(new byte[3]));
        }
        assertThat(storage.deleteRaw(videoId)).isTrue();   // thumbnail.jpg was never there
        assertThat(s3.listObjectsV2(r -> r.bucket(TestAws.RAW_BUCKET).prefix("raw/" + videoId)).contents()).isEmpty();
        assertThat(s3.listObjectsV2(r -> r.bucket(TestAws.RAW_BUCKET).prefix("raw/" + other)).contents()).hasSize(1);
        assertThat(storage.deleteRaw(videoId)).as("again: nothing to delete").isTrue();

        try (S3Client down = RawS3.limit(S3Client.builder().endpointOverride(URI.create("http://127.0.0.1:1"))
                .region(Region.EU_WEST_1).forcePathStyle(true).credentialsProvider(credentials()), SETTINGS)
                .build()) {
            assertThat(new RawStorage(down, presigner, SETTINGS, UploadPropertiesTest.defaults()).deleteRaw(videoId))
                    .as("logged, not thrown").isFalse();
        }
    }

    @Test
    void theCallLimitsAreOnTheClient() {
        var config = RawS3.limit(S3Client.builder(), new RawS3.Settings(" sparta-raw ", 1_500, 3, 10_000))
                .overrideConfiguration();
        assertThat(config.apiCallAttemptTimeout()).contains(Duration.ofMillis(1_500));
        assertThat(config.retryStrategy()).hasValueSatisfying(r -> assertThat(r.maxAttempts()).isEqualTo(3));
    }

    @Test
    void theS3SettingsAreChecked() {
        assertThat(new RawS3.Settings(" sparta-raw ", 1, 1, 10_000).rawBucket()).isEqualTo("sparta-raw");
        assertThatThrownBy(() -> new RawS3.Settings(" ", 2_000, 2, 10_000))
                .hasMessageContaining("raw-bucket must be set");
        assertThatThrownBy(() -> new RawS3.Settings("b", 0, 2, 10_000))
                .hasMessageContaining("timeout-ms must be at least 1");
        assertThatThrownBy(() -> new RawS3.Settings("b", 2_000, 0, 10_000))
                .hasMessageContaining("max-attempts must be from");
        assertThatThrownBy(() -> new RawS3.Settings("b", 2_000, null, 10_000)).hasMessageContaining("max-attempts");
        assertThatThrownBy(() -> new RawS3.Settings("b", 2_000, 2, 1_999))
                .hasMessageContaining("complete-timeout-ms must be at least timeout-ms (2000)");
        assertThat(new RawS3.Settings("b", 2_000, 2, 10_000).completeAttemptTimeout()).hasSeconds(10);
    }
}
