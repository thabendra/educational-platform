package com.sparta.video.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.video.TestRedis;
import com.sparta.video.VideoApplication;
import com.sparta.video.upload.UploadAccess.Ended;
import com.sparta.video.upload.UploadAccess.Gone;
import com.sparta.video.upload.UploadAccess.Live;
import com.sparta.video.upload.UploadCredentials.EndState;

/** The credential and the upload row together (VID-03, D132 a), on PostgreSQL and Redis. */
@Testcontainers
class UploadAccessTest {

    @Container
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @Container
    static GenericContainer<?> redisContainer = TestRedis.create();

    static JdbcTemplate sql;
    static StringRedisTemplate redis;
    static UploadCredentials credentials;
    static UploadAccess access;

    @BeforeAll
    static void migrate() {
        SpringApplication.run(VideoApplication.class, "--sparta.migrate-only=true",
                "--spring.cloud.aws.region.static=", "--spring.cloud.aws.endpoint=",
                "--spring.datasource.url=" + db.getJdbcUrl(), "--spring.datasource.username=" + db.getUsername(),
                "--SPRING_DATASOURCE_PASSWORD=" + db.getPassword());
        sql = new JdbcTemplate(new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword()));
        redis = TestRedis.template(redisContainer);
        credentials = new UploadCredentials(redis, UploadPropertiesTest.defaults());
        access = new UploadAccess(credentials, new UploadStore(sql), UploadPropertiesTest.defaults());
    }

    /** A running upload: its video, its row and its credential. */
    record Running(UUID videoId, UUID uploadId, UUID vendorId, String credential, String hash) {
    }

    static Running running() {
        UUID videoId = UUID.randomUUID();
        UUID uploadId = UUID.randomUUID();
        UUID vendorId = UUID.randomUUID();
        var issued = credentials.issue(videoId, uploadId, vendorId, Instant.now());
        sql.update("INSERT INTO videos (id, vendor_id, status, title, description, title_key, description_key,"
                + " file_size, width, height) VALUES (?, ?, 'UPLOADING', ?, 'd', ?, ?, 123456789, 1280, 720)",
                videoId, vendorId, "t" + videoId, "t" + videoId, "d" + videoId);
        sql.update("INSERT INTO uploads (id, video_id, vendor_id, s3_upload_id, credential_hash, thumbnail_ext,"
                + " last_activity_at) VALUES (?, ?, ?, 's3-id', ?, 'png', now())", uploadId, videoId, vendorId, issued.hash());
        return new Running(videoId, uploadId, vendorId, issued.credential(), issued.hash());
    }

    static void refused(Running upload, ErrorCode code) {
        assertThatThrownBy(() -> access.active(upload.credential(), upload.uploadId()))
                .isInstanceOfSatisfying(SpartaException.class, e -> assertThat(e.code()).isEqualTo(code));
    }

    @Test
    void aRunningUploadIsLiveWithItsRow() {
        Running upload = running();
        var row = access.active(upload.credential(), upload.uploadId());
        assertThat(row.videoId()).isEqualTo(upload.videoId());
        assertThat(row.s3UploadId()).isEqualTo("s3-id");
        assertThat(row.credentialHash()).isEqualTo(upload.hash());
        assertThat(row.fileSize()).isEqualTo(123_456_789L);
        assertThat(row.pausedManually()).isFalse();
        assertThat(access.open(upload.credential(), upload.uploadId(), false)).isInstanceOf(Live.class);
    }

    @Test
    void openCanSetALongerLife() {   // D138 a: a manual pause lives as long as its credential
        Running upload = running();
        assertThat(access.open(upload.credential(), upload.uploadId(), Duration.ofMinutes(20))).isInstanceOf(Live.class);
        assertThat(redis.getExpire(UploadCredentials.key(upload.hash()), TimeUnit.SECONDS)).isBetween(1199L, 1200L);
        access.open(upload.credential(), upload.uploadId(), true);
        assertThat(redis.getExpire(UploadCredentials.key(upload.hash()), TimeUnit.SECONDS)).isBetween(899L, 900L);
        access.open(upload.credential(), upload.uploadId(), (Duration) null);
        assertThat(redis.getExpire(UploadCredentials.key(upload.hash()), TimeUnit.SECONDS)).isBetween(899L, 900L);
    }

    @Test
    void aVendorSuspendedDuringTheUploadEndsItAtOnce() {   // VID-06, D143 a
        Running upload = running();
        sql.update("UPDATE uploads SET end_reason = 'VENDOR_SUSPENDED', version = version + 1 WHERE id = ?",
                upload.uploadId());
        assertThat(access.open(upload.credential(), upload.uploadId(), false))
                .isEqualTo(new UploadAccess.Ended(upload.videoId(), upload.vendorId(), EndState.ENDED));
        refused(upload, ErrorCode.UPLOAD_ENDED);
    }

    @Test
    void pausedByHandIsNotActive() {   // AC-4
        Running upload = running();
        sql.update("UPDATE uploads SET pause_kind = 'MANUAL', paused_at = now(), version = version + 1 WHERE id = ?",
                upload.uploadId());
        refused(upload, ErrorCode.UPLOAD_NOT_ACTIVE);
    }

    @Test
    void anEndedCredentialIsEnded() {
        Running upload = running();
        credentials.end(upload.hash(), EndState.CANCELLED);
        assertThat(access.open(upload.credential(), upload.uploadId(), false))
                .isEqualTo(new Ended(upload.videoId(), upload.vendorId(), EndState.CANCELLED));
        refused(upload, ErrorCode.UPLOAD_ENDED);
    }

    @Test
    void sweptButNotMarkedYetIsEndedToo() {
        Running upload = running();
        sql.update("DELETE FROM uploads WHERE id = ?", upload.uploadId());
        sql.update("UPDATE videos SET status = 'UPLOAD_ENDED', version = version + 1 WHERE id = ?", upload.videoId());
        assertThat(access.open(upload.credential(), upload.uploadId(), false))
                .isEqualTo(new Ended(upload.videoId(), upload.vendorId(), EndState.ENDED));
        refused(upload, ErrorCode.UPLOAD_ENDED);
    }

    @Test
    void completedButNotMarkedYetIsGone() {
        Running upload = running();
        sql.update("DELETE FROM uploads WHERE id = ?", upload.uploadId());
        sql.update("UPDATE videos SET status = 'PREPARING', version = version + 1 WHERE id = ?", upload.videoId());
        assertThat(access.open(upload.credential(), upload.uploadId(), false))
                .isEqualTo(new Gone(upload.videoId(), upload.vendorId(), "PREPARING"));
        refused(upload, ErrorCode.UPLOAD_NOT_FOUND);
    }

    @Test
    void anotherUploadsCredentialOpensNothing() {   // AC-3
        Running a = running();
        Running b = running();
        assertThatThrownBy(() -> access.active(a.credential(), b.uploadId()))
                .isInstanceOfSatisfying(SpartaException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.UPLOAD_CREDENTIAL_INVALID));
    }
}
