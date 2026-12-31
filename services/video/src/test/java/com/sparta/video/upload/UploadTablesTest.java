package com.sparta.video.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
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
        sql.update("INSERT INTO uploads (id, video_id, vendor_id, s3_upload_id, credential_hash, thumbnail_ext,"
                + " last_activity_at) VALUES (?, ?, ?, 's3', ?, 'jpg', now())", UUID.randomUUID(), video, vendor, "a".repeat(64));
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
    void processingJobs_andTheThumbnailsExtension() {
        UUID vendor = UUID.randomUUID();
        UUID video = video(vendor, "PREPARING", "job", "job");
        sql.update("INSERT INTO processing_jobs (id, video_id, attempt, status) VALUES (?, ?, 1, 'QUEUED')",
                UUID.randomUUID(), video);
        assertThatThrownBy(() -> sql.update("INSERT INTO processing_jobs (id, video_id, attempt, status)"
                + " VALUES (?, ?, 1, 'QUEUED')", UUID.randomUUID(), video))
                .hasMessageContaining("processing_jobs_attempt_uk");
        assertThatThrownBy(() -> sql.update("INSERT INTO processing_jobs (id, video_id, attempt, status)"
                + " VALUES (?, ?, 4, 'QUEUED')", UUID.randomUUID(), video))
                .hasMessageContaining("processing_jobs_attempt_ck");
        assertThatThrownBy(() -> sql.update("INSERT INTO processing_jobs (id, video_id, attempt, status)"
                + " VALUES (?, ?, 2, 'WAITING')", UUID.randomUUID(), video))
                .hasMessageContaining("processing_jobs_status_ck");
        assertThatThrownBy(() -> sql.update("UPDATE processing_jobs SET status = 'RUNNING' WHERE video_id = ?",
                video)).hasMessageContaining("version not raised");
        UUID uploading = video(vendor, "UPLOADING", "ext", "ext");
        assertThatThrownBy(() -> sql.update("INSERT INTO uploads (id, video_id, vendor_id, s3_upload_id,"
                + " credential_hash, thumbnail_ext, last_activity_at) VALUES (?, ?, ?, 's3', ?, 'gif', now())",
                UUID.randomUUID(), uploading, vendor, "a".repeat(64)))
                .hasMessageContaining("uploads_thumbnail_ext_ck");
    }

    @Test
    void pauseResumeAndCancelsSql() {
        UUID vendor = UUID.randomUUID();
        UUID video = video(vendor, "UPLOADING", "pause", "pause");
        upload(vendor, video);
        UUID uploadId = sql.queryForObject("SELECT id FROM uploads WHERE video_id = ?", UUID.class, video);
        UploadStore store = new UploadStore(sql);
        sql.update("UPDATE uploads SET last_activity_at = now() - interval '5 minutes', version = version + 1"
                + " WHERE id = ?", uploadId);

        assertThat(store.pause(uploadId)).isTrue();
        var paused = store.upload(uploadId).orElseThrow();
        assertThat(paused.pausedManually()).isTrue();
        assertThat(store.pause(uploadId)).as("a repeat keeps the first paused_at").isFalse();
        assertThat(store.upload(uploadId).orElseThrow().pausedAt()).isEqualTo(paused.pausedAt());

        assertThat(store.resume(uploadId)).isTrue();
        var resumed = store.upload(uploadId).orElseThrow();
        assertThat(resumed.pausedManually()).isFalse();
        assertThat(resumed.pausedAt()).isNull();
        assertThat(resumed.lastActivityAt()).isAfter(paused.lastActivityAt());
        assertThat(store.resume(uploadId)).as("resume after a network loss: no pause to clear").isTrue();

        assertThat(store.endUpload(video)).contains(new UploadStore.EndedVideo(1, "pause"));
        assertThat(store.videoStatus(video)).contains("UPLOAD_ENDED");
        assertThat(store.endUpload(video)).as("only from UPLOADING").isEmpty();
        assertThat(store.deleteUpload(uploadId)).isTrue();
        assertThat(store.pause(uploadId)).isFalse();
        assertThat(store.resume(uploadId)).isFalse();
        UUID preparing = video(vendor, "PREPARING", "won", "won");
        assertThat(store.endUpload(preparing)).as("complete won").isEmpty();
    }

    /** An upload of its own vendor, its activity and pause set back by these many seconds (null: not paused). */
    private UUID aged(long silentSec, Long pausedSec) {
        UUID vendor = UUID.randomUUID();
        UUID video = video(vendor, "UPLOADING", "s" + vendor, "s" + vendor);
        upload(vendor, video);
        sql.update("UPDATE uploads SET last_activity_at = now() - make_interval(secs => ?), pause_kind = ?,"
                + " paused_at = CASE WHEN ? THEN now() - make_interval(secs => ?) END, version = version + 1"
                + " WHERE vendor_id = ?", silentSec, pausedSec == null ? null : "MANUAL", pausedSec != null,
                pausedSec == null ? 0 : pausedSec, vendor);
        return vendor;
    }

    @Test
    void theRowsTheSweeperEnds() {   // VID-06
        UploadStore store = new UploadStore(sql);
        UUID silent = aged(11 * 60, null);               // AC-2
        UUID alive = aged(2 * 60, null);                 // AC-3
        UUID pausedLong = aged(30 * 60, 21L * 60);       // AC-1
        UUID pausedShort = aged(30 * 60, 5L * 60);       // silent too, but a manual pause has its own 20 minutes
        UUID suspended = aged(0, null);

        assertThat(store.markEndReason(suspended, "VENDOR_SUSPENDED")).hasSize(1).allMatch(h -> h.length() == 64);
        assertThat(store.markEndReason(suspended, "VENDOR_REMOVED")).as("the first reason stays").isEmpty();
        assertThat(store.markEndReason(UUID.randomUUID(), "VENDOR_REMOVED")).isEmpty();
        assertThatThrownBy(() -> sql.update("UPDATE uploads SET end_reason = 'OTHER', version = version + 1"
                + " WHERE vendor_id = ?", alive)).hasMessageContaining("uploads_end_reason_ck");

        var swept = store.sweepable(Duration.ofMinutes(20), Duration.ofMinutes(10), 100);
        java.util.Map<UUID, UploadStore.SweepRule> rules = new java.util.HashMap<>();
        swept.forEach(s -> rules.put(s.upload().vendorId(), s.rule()));
        assertThat(rules).containsEntry(silent, UploadStore.SweepRule.NETWORK)
                .containsEntry(pausedLong, UploadStore.SweepRule.MANUAL_PAUSE)
                .containsEntry(suspended, UploadStore.SweepRule.VENDOR_SUSPENDED)
                .doesNotContainKeys(alive, pausedShort);
        assertThat(swept).allSatisfy(s -> assertThat(s.upload().thumbnailExt()).isEqualTo("jpg"));
        assertThat(swept.stream().filter(s -> s.upload().vendorId().equals(suspended)).findFirst().orElseThrow()
                .upload().endReason()).isEqualTo("VENDOR_SUSPENDED");
        var activity = swept.stream().map(s -> s.upload().lastActivityAt()).toList();
        assertThat(activity).as("oldest first").isSortedAccordingTo(java.util.Comparator.naturalOrder());
        assertThat(store.sweepable(Duration.ofMinutes(20), Duration.ofMinutes(10), 1)).hasSize(1);
    }

    @Test
    void completesTransactionSql() {
        UUID vendor = UUID.randomUUID();
        UUID video = video(vendor, "UPLOADING", "tx", "tx");
        upload(vendor, video);
        UUID uploadId = sql.queryForObject("SELECT id FROM uploads WHERE video_id = ?", UUID.class, video);
        UploadStore store = new UploadStore(sql);
        assertThat(store.upload(uploadId)).hasValueSatisfying(row -> assertThat(row.thumbnailExt()).isEqualTo("jpg"));
        assertThat(store.markPreparing(video)).contains(new UploadStore.Prepared(1, "tx"));
        assertThat(store.markPreparing(video)).as("only from UPLOADING").isEmpty();
        assertThat(store.deleteUpload(uploadId)).isTrue();
        assertThat(store.deleteUpload(uploadId)).isFalse();
        UUID job = UUID.randomUUID();
        store.insertJob(job, video, 1);
        assertThat(sql.queryForMap("SELECT video_id, attempt, status FROM processing_jobs WHERE id = ?", job))
                .containsEntry("video_id", video).containsEntry("attempt", 1).containsEntry("status",
                        "QUEUED");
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
