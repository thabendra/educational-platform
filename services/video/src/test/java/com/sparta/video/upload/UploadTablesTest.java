package com.sparta.video.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.video.VideoApplication;

/**
 * V2 videos and V3 uploads on PostgreSQL, migrated as the chart's Flyway Job does (migrate-only mode): the partial
 * unique keys count only the videos that still count (CR-09, CR-11), one upload per vendor (FR-UP-21), and the common
 * version rule.
 */
@Testcontainers
class UploadTablesTest {

    @Container
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    static JdbcTemplate sql;

    @BeforeAll
    static void migrate() {
        SpringApplication.run(VideoApplication.class, "--sparta.migrate-only=true",
                "--spring.cloud.aws.region.static=", "--spring.cloud.aws.endpoint=",
                "--spring.datasource.url=" + db.getJdbcUrl(), "--spring.datasource.username=" + db.getUsername(),
                "--SPRING_DATASOURCE_PASSWORD=" + db.getPassword());
        sql = new JdbcTemplate(new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword()));
    }

    private static UUID video(UUID vendor, String status, String titleKey, String descriptionKey) {
        UUID id = UUID.randomUUID();
        sql.update("INSERT INTO videos (id, vendor_id, status, title, description, title_key, description_key,"
                + " file_size, width, height) VALUES (?, ?, ?, ?, ?, ?, ?, 1, 1280, 720)", id, vendor, status,
                titleKey, descriptionKey, titleKey, descriptionKey);
        return id;
    }

    private static void upload(UUID vendor, UUID video) {
        sql.update("INSERT INTO uploads (id, video_id, vendor_id, s3_upload_id, credential_hash, last_activity_at)"
                + " VALUES (?, ?, ?, 's3', ?, now())", UUID.randomUUID(), video, vendor, "a".repeat(64));
    }

    @Test
    void aTitleOrDescriptionCountsOnlyWhileItsVideoCounts() {
        UUID vendor = UUID.randomUUID();
        video(vendor, "AVAILABLE", "introtoc", "d1");
        assertThatThrownBy(() -> video(vendor, "UPLOADING", "introtoc", "d2"))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("videos_title_uk");
        assertThatThrownBy(() -> video(vendor, "DELETE_FAILED", "other", "d1"))
                .hasMessageContaining("videos_description_uk");
        video(UUID.randomUUID(), "UPLOADING", "introtoc", "d1");   // another channel
        UUID otherVendor = UUID.randomUUID();
        video(otherVendor, "REJECTED", "same", "same");            // CR-09: rejected, ended, deleted don't count
        video(otherVendor, "UPLOAD_ENDED", "same", "same");
        video(otherVendor, "DELETED", "same", "same");
        video(otherVendor, "PREPARING", "same", "same");
        assertThat(sql.queryForObject("SELECT count(*) FROM videos WHERE vendor_id = ?", Long.class, otherVendor))
                .isEqualTo(4);
    }

    @Test
    void aLongDescriptionKeyFitsItsIndex() {
        // Random CJK characters: 5,000 of 3 bytes each, which PostgreSQL can't compress below the btree limit.
        java.util.Random random = new java.util.Random(11);
        StringBuilder key = new StringBuilder();
        while (key.length() < 5_000) {
            key.appendCodePoint(0x4E00 + random.nextInt(20_000));
        }
        UUID vendor = UUID.randomUUID();
        video(vendor, "AVAILABLE", "long", key.toString());
        assertThatThrownBy(() -> video(vendor, "UPLOADING", "other", key.toString()))
                .hasMessageContaining("videos_description_uk");
    }

    @Test
    void oneUploadAtATimePerVendor() {
        UUID vendor = UUID.randomUUID();
        upload(vendor, video(vendor, "UPLOADING", "a", "a"));
        UUID second = video(vendor, "UPLOADING", "b", "b");
        assertThatThrownBy(() -> upload(vendor, second)).hasMessageContaining("uploads_vendor_uk");
        assertThatThrownBy(() -> upload(UUID.randomUUID(), UUID.randomUUID()))
                .hasMessageContaining("uploads_video_id_fk");
    }

    @Test
    void statusesPausesAndTheVersionRule() {
        UUID vendor = UUID.randomUUID();
        assertThatThrownBy(() -> video(vendor, "LIVE", "x", "x")).hasMessageContaining("videos_status_ck");
        UUID id = video(vendor, "UPLOADING", "y", "y");
        assertThatThrownBy(() -> sql.update("UPDATE videos SET status = 'PREPARING' WHERE id = ?", id))
                .hasMessageContaining("version not raised");
        sql.update("UPDATE videos SET status = 'PREPARING', version = version + 1 WHERE id = ?", id);
        assertThatThrownBy(() -> sql.update("UPDATE videos SET view_count = -1, version = version + 1 WHERE id = ?",
                id)).hasMessageContaining("videos_counts_ck");
        UUID uploading = video(vendor, "UPLOADING", "z", "z");
        upload(vendor, uploading);
        assertThatThrownBy(() -> sql.update("UPDATE uploads SET pause_kind = 'NETWORK', version = version + 1"))
                .hasMessageContaining("uploads_pause_ck");
    }
}
