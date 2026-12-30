package com.sparta.worker.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.transfer.s3.S3TransferManager;
import software.amazon.awssdk.transfer.s3.model.CompletedDirectoryUpload;

/**
 * The CRT client and the Transfer Manager as the Worker builds them, on real S3 (LocalStack): a rendition folder is
 * uploaded with its headers; a file of another kind fails the whole folder's upload (D94).
 */
@Testcontainers
class UploadTransferConfigurationTest {

    /** The same image as deploy/local/versions.env. */
    @Container
    static final LocalStackContainer AWS =
            new LocalStackContainer(DockerImageName.parse("localstack/localstack:4.14.0"));

    static final String MEDIA = "sparta-media";

    static S3AsyncClient crt;
    static S3TransferManager transfers;

    @TempDir
    Path temp;

    @BeforeAll
    static void clients() {
        var credentials = StaticCredentialsProvider.create(
                AwsBasicCredentials.create(AWS.getAccessKey(), AWS.getSecretKey()));
        crt = TransferConfiguration.crtClient(credentials, () -> Region.of(AWS.getRegion()), 32,
                AWS.getEndpoint().toString(), true).build();
        transfers = new TransferConfiguration().streamTransferManager(crt);
        crt.createBucket(request -> request.bucket(MEDIA)).join();
    }

    static HeadObjectResponse head(String key) {
        return crt.headObject(request -> request.bucket(MEDIA).key(key)).join();
    }

    CompletedDirectoryUpload upload(Path folder, String prefix) {
        return transfers.uploadDirectory(request -> request.source(folder).bucket(MEDIA).s3Prefix(prefix)
                .uploadFileRequestTransformer(file -> {
                    var built = file.build();
                    file.putObjectRequest(ObjectHeaders.withHeaders(built.putObjectRequest(), built.source()));
                })).completionFuture().join();
    }

    @Test
    void aRenditionFolderIsUploadedWithItsHeaders() throws Exception {
        Path folder = Files.createDirectories(temp.resolve("v720"));
        Files.write(folder.resolve("init.mp4"), new byte[1024]);
        for (int n = 1; n <= 20; n++) {
            Files.write(folder.resolve("seg_%05d.m4s".formatted(n)), new byte[4096]);
        }
        Files.writeString(folder.resolve("index.m3u8"), "#EXTM3U\n");

        CompletedDirectoryUpload done = upload(folder, "streams/video-1/v720");

        assertThat(done.failedTransfers()).isEmpty();
        HeadObjectResponse segment = head("streams/video-1/v720/seg_00020.m4s");
        assertThat(segment.contentType()).isEqualTo("video/mp4");
        assertThat(segment.cacheControl()).isEqualTo("public, max-age=31536000, immutable");
        assertThat(segment.contentLength()).isEqualTo(4096);
        assertThat(head("streams/video-1/v720/index.m3u8").contentType()).isEqualTo("application/vnd.apple.mpegurl");
        assertThat(crt.listObjectsV2(request -> request.bucket(MEDIA).prefix("streams/video-1/v720/")).join()
                .keyCount()).isEqualTo(22);
    }

    @Test
    void aFileOfAnotherKindFailsTheWholeFoldersUpload() throws Exception {
        Path folder = Files.createDirectories(temp.resolve("v480"));
        Files.write(folder.resolve("seg_00001.m4s"), new byte[16]);
        Files.writeString(folder.resolve("ffmpeg2pass-0.log"), "left by the encoder");

        assertThatThrownBy(() -> upload(folder, "streams/video-2/v480"))
                .hasRootCauseInstanceOf(IllegalArgumentException.class)
                .hasRootCauseMessage("no stream file type for ffmpeg2pass-0.log: only .m4s, .mp4, .m3u8, .mpd and "
                        + ".json are published");
        assertThat(crt.listObjectsV2(request -> request.bucket(MEDIA).prefix("streams/video-2/v480/ffmpeg")).join()
                .keyCount()).as("never published").isZero();
    }

    @Test
    void theRetriesAreThree() {
        assertThat(TransferConfiguration.RETRIES).isEqualTo(3);
    }
}
