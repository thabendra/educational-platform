package com.sparta.video.processing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;

import com.sparta.video.TestAws;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

/** A video's streams and card image in sparta-media, deleted on LocalStack (VID-07, D146 a). */
@Testcontainers
class MediaFilesTest {

    @Container
    static LocalStackContainer aws = TestAws.create();

    static S3Client s3;
    static MediaFiles files;

    @BeforeAll
    static void bucket() {
        s3 = TestAws.s3(aws);
        s3.createBucket(b -> b.bucket(TestAws.MEDIA_BUCKET));
        files = new MediaFiles(s3, new MediaFiles.Bucket(" " + TestAws.MEDIA_BUCKET + " "));
    }

    @AfterAll
    static void close() {
        s3.close();
    }

    static void put(String key) {
        s3.putObject(r -> r.bucket(TestAws.MEDIA_BUCKET).key(key), RequestBody.fromBytes(new byte[2]));
    }

    static List<String> keys(String prefix) {
        return s3.listObjectsV2(r -> r.bucket(TestAws.MEDIA_BUCKET).prefix(prefix)).contents().stream()
                .map(o -> o.key()).toList();
    }

    @Test
    void theStreamsAndTheCardImageGo_othersStay() {
        UUID videoId = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        for (String name : List.of("master.m3u8", "manifest.mpd", "meta.json", "720p/init.mp4", "720p/seg-1.m4s",
                "720p/seg-2.m4s")) {
            put(MediaFiles.streamsPrefix(videoId) + name);
        }
        put(MediaFiles.thumbnailsPrefix(videoId) + "1.jpg");
        put(MediaFiles.streamsPrefix(other) + "master.m3u8");
        put(MediaFiles.thumbnailsPrefix(other) + "1.jpg");

        assertThat(files.deleteVideo(videoId)).isTrue();
        assertThat(keys("streams/" + videoId)).isEmpty();
        assertThat(keys("thumbnails/" + videoId)).isEmpty();
        assertThat(keys("streams/" + other)).hasSize(1);
        assertThat(keys("thumbnails/" + other)).hasSize(1);
        assertThat(files.deleteVideo(videoId)).as("again, or never made: nothing left").isTrue();
        assertThat(MediaFiles.streamsPrefix(videoId)).isEqualTo("streams/" + videoId + "/");
    }

    @Test
    void s3DownIsLoggedNotThrown_andTheBucketMustBeSet() {
        try (S3Client down = S3Client.builder().endpointOverride(URI.create("http://127.0.0.1:1"))
                .region(Region.EU_WEST_1).forcePathStyle(true).credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create("a", "b"))).build()) {
            assertThat(new MediaFiles(down, new MediaFiles.Bucket("b")).deleteVideo(UUID.randomUUID())).isFalse();
        }
        assertThatThrownBy(() -> new MediaFiles.Bucket(" ")).hasMessageContaining("media-bucket must be set");
    }
}
