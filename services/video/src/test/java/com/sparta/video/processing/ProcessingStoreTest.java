package com.sparta.video.processing;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.video.VideoApplication;
import com.sparta.video.processing.ProcessingStore.Processed;

/** The SQL of a processing result on PostgreSQL (VID-07): each change only from the status it leaves. */
@Testcontainers
class ProcessingStoreTest {

    @Container
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    static JdbcTemplate sql;
    static ProcessingStore store;

    @BeforeAll
    static void migrate() {
        SpringApplication.run(VideoApplication.class, "--sparta.migrate-only=true",
                "--spring.cloud.aws.region.static=", "--spring.cloud.aws.endpoint=",
                "--spring.datasource.url=" + db.getJdbcUrl(), "--spring.datasource.username=" + db.getUsername(),
                "--SPRING_DATASOURCE_PASSWORD=" + db.getPassword());
        sql = new JdbcTemplate(new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword()));
        store = new ProcessingStore(sql);
    }

    static UUID video(String status) {
        UUID id = UUID.randomUUID();
        sql.update("INSERT INTO videos (id, vendor_id, status, title, description, title_key, description_key,"
                + " file_size, width, height) VALUES (?, ?, ?, ?, 'about', ?, ?, 1, 1280, 720)", id, UUID.randomUUID(),
                status, "T " + id, "t" + id, "d" + id);
        return id;
    }

    static final Processed DONE = new Processed(List.of("720p", "480p", "360p", "240p"), 3540, 1280, 720,
            "thumbnails/x/1.jpg");

    @Test
    void publishOnlyFromPreparing() {
        UUID id = video("PREPARING");
        var published = store.publish(id, DONE).orElseThrow();
        assertThat(published.title()).isEqualTo("T " + id);
        assertThat(published.description()).isEqualTo("about");
        assertThat(published.version()).isEqualTo(1);
        assertThat(published.publishedAt()).isAfter(Instant.now().minusSeconds(30));
        Map<String, Object> row = sql.queryForMap("SELECT status, array_to_string(ladder, ',') AS ladder, duration_s,"
                + " thumbnail_key FROM videos WHERE id = ?", id);
        assertThat(row).containsEntry("status", "AVAILABLE").containsEntry("ladder", "720p,480p,360p,240p")
                .containsEntry("duration_s", 3540).containsEntry("thumbnail_key", "thumbnails/x/1.jpg");
        assertThat(store.publish(id, DONE)).as("a duplicate DONE: 0 rows").isEmpty();
        assertThat(store.publish(video("DELETING"), DONE)).as("a late DONE").isEmpty();
    }

    @Test
    void rejectAndTheFailedDelete() {
        UUID rejected = video("PREPARING");
        assertThat(store.reject(rejected, "words")).isPresent();
        assertThat(sql.queryForObject("SELECT rejected_reason FROM videos WHERE id = ?", String.class, rejected))
                .isEqualTo("words");
        assertThat(store.reject(rejected, "again")).isEmpty();
        assertThat(store.startDeleting(rejected, "x")).as("not PREPARING any more").isEmpty();

        UUID failed = video("PREPARING");
        assertThat(store.startDeleting(failed, RejectReasons.FAILED)).isPresent();
        assertThat(store.status(failed)).contains("DELETING");
        assertThat(store.finishDeleting(failed, true)).isTrue();
        assertThat(sql.queryForMap("SELECT status, deleted_at IS NOT NULL AS gone, raw_deleted_at IS NOT NULL AS raw"
                + " FROM videos WHERE id = ?", failed)).containsEntry("status", "DELETED").containsEntry("gone", true)
                .containsEntry("raw", true);
        assertThat(store.finishDeleting(failed, true)).isFalse();

        UUID stuck = video("PREPARING");
        store.startDeleting(stuck, RejectReasons.FAILED);
        assertThat(store.finishDeleting(stuck, false)).isTrue();
        assertThat(store.status(stuck)).contains("DELETE_FAILED");
        assertThat(store.status(UUID.randomUUID())).isEmpty();
    }

    @Test
    void theJobAndTheChannel() {
        UUID id = video("PREPARING");
        UUID job = UUID.randomUUID();
        sql.update("INSERT INTO processing_jobs (id, video_id, attempt, status) VALUES (?, ?, 1, 'QUEUED')", job, id);
        assertThat(store.finishJob(job, false, "NOT_LANDSCAPE")).isTrue();
        assertThat(sql.queryForMap("SELECT status, error, finished_at IS NOT NULL AS ended FROM processing_jobs"
                + " WHERE id = ?", job)).containsEntry("status", "FAILED").containsEntry("error", "NOT_LANDSCAPE")
                .containsEntry("ended", true);
        assertThat(store.finishJob(job, true, null)).as("ended once").isFalse();
        assertThat(store.finishJob(UUID.randomUUID(), true, null)).isFalse();

        UUID vendor = UUID.randomUUID();
        sql.update("INSERT INTO vendor_copy (vendor_id, channel_name, name_version, status, status_version,"
                + " rights_accepted, rights_version) VALUES (?, 'Kim Films', 7, 'ACTIVE', 1, true, 1)", vendor);
        assertThat(store.channel(vendor)).contains(new ProcessingStore.Channel("Kim Films", 7));
        assertThat(store.channel(UUID.randomUUID())).isEmpty();
        assertThat(ProcessingStore.array(List.of("1080p", "720p"))).isEqualTo("{1080p,720p}");
    }
}
