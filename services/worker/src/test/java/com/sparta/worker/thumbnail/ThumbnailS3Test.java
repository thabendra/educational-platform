package com.sparta.worker.thumbnail;

import static com.sparta.worker.thumbnail.TestImages.SECRET;
import static com.sparta.worker.thumbnail.TestImages.contains;
import static com.sparta.worker.thumbnail.TestImages.jpg;
import static com.sparta.worker.thumbnail.TestImages.plain;
import static com.sparta.worker.thumbnail.TestImages.png;
import static com.sparta.worker.thumbnail.TestImages.tiff;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;

import com.sparta.contracts.events.ProcessVideo;
import com.sparta.contracts.events.ProcessingResult.Reason;
import com.sparta.worker.WorkerProperties;
import com.sparta.worker.job.JobSteps;
import com.sparta.worker.job.MediaStore;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

/**
 * The thumbnail step on real S3 (LocalStack): AC-1 the card image at thumbnails/{id}/1.jpg with its type and cache
 * header, AC-2 the invalid uploads, AC-3 no upload; nothing is written for a rejected job.
 */
@Testcontainers
class ThumbnailS3Test {

    /** The same image as deploy/local/versions.env. */
    @Container
    static final LocalStackContainer AWS =
            new LocalStackContainer(DockerImageName.parse("localstack/localstack:4.14.0"));

    static final String RAW = "sparta-raw";
    static final String MEDIA = "sparta-media";
    /** video.upload.thumbnail-max-bytes of the catalogue: 2 MB. */
    static final int MAX_BYTES = 2_097_152;

    static S3Client s3;
    static MediaStore store;
    static Thumbnail thumbnails;

    @BeforeAll
    static void clients() {
        s3 = S3Client.builder().endpointOverride(AWS.getEndpoint()).region(Region.of(AWS.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(AWS.getAccessKey(), AWS.getSecretKey())))
                .forcePathStyle(true).build();
        s3.createBucket(request -> request.bucket(RAW));
        s3.createBucket(request -> request.bucket(MEDIA));
        store = new MediaStore(s3, new WorkerProperties(1, 300, 3, new WorkerProperties.S3(RAW, MEDIA, 32),
                new WorkerProperties.Ladder(List.of(1080, 720, 480, 360, 240), List.of(5000, 2800, 1400, 800, 400)),
                new WorkerProperties.Thumbnail(1280, 85), new WorkerProperties.Cmaf(4, 2),
                new WorkerProperties.Audio(128), new WorkerProperties.Encode("veryfast", 10)));
        thumbnails = new Thumbnail(store, new ThumbnailImage(1280, 720, 85), MAX_BYTES);
    }

    static ProcessVideo job(UUID videoId, String extension) {
        return new ProcessVideo(UUID.randomUUID(), videoId, 1, "raw/" + videoId + "/source.mp4",
                "raw/" + videoId + "/thumbnail." + extension, null);
    }

    static ProcessVideo upload(byte[] bytes, String extension) {
        ProcessVideo job = job(UUID.randomUUID(), extension);
        s3.putObject(request -> request.bucket(RAW).key(job.thumbnailKey()), RequestBody.fromBytes(bytes));
        return job;
    }

    static boolean written(UUID videoId) {
        return !s3.listObjectsV2(request -> request.bucket(MEDIA).prefix("thumbnails/" + videoId + "/")).contents()
                .isEmpty();
    }

    static void assertRejected(ProcessVideo job, Reason reason) {
        assertThatThrownBy(() -> thumbnails.make(job)).isInstanceOfSatisfying(JobSteps.Rejected.class,
                rejected -> assertThat(rejected.reason()).isEqualTo(reason));
        assertThat(written(job.videoId())).as("nothing written for a rejected job").isFalse();
    }

    /** A real JPG made larger with bytes after its end marker. */
    static byte[] jpgOf(int size) {
        byte[] image = jpg(plain(800, 450));
        return Arrays.copyOf(image, size);
    }

    @Test
    void ac1APngWithGpsBecomesTheStandardJpgAtTheVersionedKey() throws Exception {
        byte[] upload = TestImages.withChunk(png(plain(3000, 2000)), "eXIf", tiff(false, 1, SECRET));
        ProcessVideo job = upload(upload, "png");

        String key = thumbnails.make(job);

        assertThat(key).isEqualTo("thumbnails/" + job.videoId() + "/1.jpg");
        ResponseBytes<GetObjectResponse> stored = s3.getObjectAsBytes(request -> request.bucket(MEDIA).key(key));
        assertThat(stored.response().contentType()).isEqualTo("image/jpeg");
        assertThat(stored.response().cacheControl()).isEqualTo("public, max-age=31536000, immutable");
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(stored.asByteArray()));
        assertThat(image.getWidth()).isEqualTo(1080);
        assertThat(image.getHeight()).isEqualTo(720);
        assertThat(contains(stored.asByteArray(), SECRET.getBytes(StandardCharsets.US_ASCII))).isFalse();
    }

    @Test
    void aTryAgainWritesTheSameKey() throws Exception {
        ProcessVideo job = upload(jpg(plain(1920, 1080)), "jpg");
        assertThat(thumbnails.make(job)).isEqualTo(thumbnails.make(job));
        assertThat(s3.listObjectsV2(request -> request.bucket(MEDIA).prefix("thumbnails/" + job.videoId() + "/"))
                .keyCount()).isEqualTo(1);
    }

    @Test
    void theBytesDecideNotTheName() throws Exception {
        assertThat(thumbnails.make(upload(jpg(plain(640, 360)), "png"))).endsWith("/1.jpg");
    }

    @Test
    void ac2ARenamedExeIsInvalid() {
        byte[] exe = TestImages.concat("MZ".getBytes(StandardCharsets.US_ASCII), new byte[4094]);
        assertRejected(upload(exe, "jpg"), Reason.THUMBNAIL_INVALID);
    }

    @Test
    void ac2AJpgOf3MbIsInvalidAndOneOfExactly2MbIsKept() throws Exception {
        assertRejected(upload(jpgOf(3 * 1024 * 1024), "jpg"), Reason.THUMBNAIL_INVALID);
        assertThat(thumbnails.make(upload(jpgOf(MAX_BYTES), "jpg"))).endsWith("/1.jpg");
    }

    @Test
    void ac2APngOf20000PixelsIsInvalid() {
        assertRejected(upload(png(plain(20_000, 100)), "png"), Reason.THUMBNAIL_INVALID);
    }

    @Test
    void ac3NoThumbnailInS3IsMissing() {
        assertRejected(job(UUID.randomUUID(), "jpg"), Reason.THUMBNAIL_MISSING);
    }

    @Test
    void aFileLargerThanAskedIsReadOnlyOneByteBeyond() throws Exception {
        ProcessVideo job = upload(jpgOf(100_000), "jpg");
        assertThat(store.rawBytes(job.thumbnailKey(), 1000))
                .hasValueSatisfying(bytes -> assertThat(bytes).hasSize(1001));
        assertThat(store.rawBytes(job.thumbnailKey(), MAX_BYTES)).hasValueSatisfying(bytes ->
                assertThat(bytes).hasSize(100_000));
        assertThat(store.rawBytes("raw/" + UUID.randomUUID() + "/thumbnail.jpg", MAX_BYTES)).isEmpty();
        assertThat(store.rawSize(job.thumbnailKey())).hasValue(100_000);
    }

    @Test
    void aWrongSizeLimitStopsTheStart() {
        for (long limit : new long[] {0, Thumbnail.LARGEST_LIMIT + 1L}) {
            assertThatThrownBy(() -> new Thumbnail(store, new ThumbnailImage(1280, 720, 85), limit))
                    .hasMessageContaining("sparta.video.upload.thumbnail-max-bytes");
        }
    }
}
