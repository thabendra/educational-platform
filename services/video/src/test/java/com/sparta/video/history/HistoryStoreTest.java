package com.sparta.video.history;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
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
import com.sparta.video.history.HistoryStore.After;
import com.sparta.video.history.HistoryStore.Entry;
import com.sparta.video.history.HistoryStore.Resume;
import com.sparta.video.history.HistoryStore.Save;

/** watch_history's SQL on PostgreSQL (VID-11): the played-time rule, resume, the History list and the removals. */
@Testcontainers
class HistoryStoreTest {

    @Container
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    static JdbcTemplate sql;
    static HistoryStore store;
    static final int DAYS = 7;

    @BeforeAll
    static void migrate() {
        SpringApplication.run(VideoApplication.class, "--sparta.migrate-only=true",
                "--spring.cloud.aws.region.static=", "--spring.cloud.aws.endpoint=",
                "--spring.datasource.url=" + db.getJdbcUrl(), "--spring.datasource.username=" + db.getUsername(),
                "--SPRING_DATASOURCE_PASSWORD=" + db.getPassword());
        sql = new JdbcTemplate(new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword()));
        store = new HistoryStore(sql);
    }

    static UUID vendor(String channel) {
        UUID id = UUID.randomUUID();
        sql.update("INSERT INTO vendor_copy (vendor_id, channel_name, name_version, status, status_version,"
                + " rights_accepted, rights_version) VALUES (?, ?, 1, 'ACTIVE', 1, true, 1)", id, channel);
        return id;
    }

    static UUID video(UUID vendor, String title, String status) {
        UUID id = UUID.randomUUID();
        sql.update("INSERT INTO videos (id, vendor_id, status, title, description, title_key, description_key,"
                + " file_size, width, height, duration_s, view_count, thumbnail_key, published_at)"
                + " VALUES (?, ?, ?, ?, 'd', ?, ?, 1, 1280, 720, 3540, 5, ?, now())", id, vendor, status, title,
                "t" + id, "d" + id, "thumbnails/" + id + "/1.jpg");
        return id;
    }

    static UUID video() {
        return video(vendor("Channel"), "A video", "AVAILABLE");
    }

    static Instant ago(long seconds) {
        return Instant.now().minusSeconds(seconds);
    }

    /** Moves a row's last save back in time (the trigger wants the version to go up). */
    static void lastWatched(UUID user, UUID video, Instant at) {
        sql.update("UPDATE watch_history SET last_watched_at = ?, version = version + 1 WHERE user_id = ?"
                + " AND video_id = ?", Timestamp.from(at), user, video);
    }

    static Map<String, Object> row(UUID user, UUID video) {
        return sql.queryForMap("SELECT position_s, played_s, finished FROM watch_history WHERE user_id = ?"
                + " AND video_id = ?", user, video);
    }

    static int played(UUID user, UUID video) {
        return ((Number) row(user, video).get("played_s")).intValue();
    }

    void save(UUID user, UUID video, int position, int played, boolean ended, Instant start) {
        store.save(new Save(user, video, position, played, ended, start), DAYS);
    }

    @Test
    void theFirstSaveMakesTheRow_andCountsOnlyTheTimeSinceTheStreamStarted() {
        UUID user = UUID.randomUUID();
        UUID video = video();
        save(user, video, 12, 600, false, ago(30));
        assertThat(row(user, video)).containsEntry("position_s", 12).containsEntry("finished", false);
        assertThat(played(user, video)).as("600 claimed, 30 s since the start").isBetween(29, 31);

        UUID noStart = video();
        save(user, noStart, 12, 600, false, null);
        assertThat(played(user, noStart)).as("no stream_start: nothing counts, the position is kept").isZero();
        assertThat(row(user, noStart)).containsEntry("position_s", 12);
    }

    @Test
    void ac8_yesterdays20MinutesPlus5MoreAreSummed() {
        UUID user = UUID.randomUUID();
        UUID video = video();
        save(user, video, 1200, 0, false, null);
        sql.update("UPDATE watch_history SET played_s = 1200, version = version + 1 WHERE user_id = ?", user);
        lastWatched(user, video, ago(86_400));
        assertThat(store.resume(user, video, DAYS)).isEqualTo(new Resume(1200, 1200));

        save(user, video, 1500, 1500, false, ago(300));   // today's stream started 5 minutes ago
        assertThat(played(user, video)).isEqualTo(1500);
    }

    @Test
    void ac9_ac10_aSaveGrowsOnlyByTheTimeSinceTheLastOne_andARepeatAddsNothing() {
        UUID user = UUID.randomUUID();
        UUID video = video();
        save(user, video, 100, 100, false, ago(3600));
        sql.update("UPDATE watch_history SET played_s = 100, version = version + 1 WHERE user_id = ?", user);
        lastWatched(user, video, ago(10));

        save(user, video, 110, 700, false, ago(3600));   // claims 10 more minutes
        assertThat(played(user, video)).as("about 10 s more").isBetween(109, 112);
        assertThat(row(user, video)).containsEntry("position_s", 110);

        int once = played(user, video);
        save(user, video, 110, 700, false, ago(3600));   // the same save again
        assertThat(played(user, video)).isBetween(once, once + 1);

        save(user, video, 50, 10, false, ago(3600));     // a lower total never takes time away
        assertThat(played(user, video)).isGreaterThanOrEqualTo(once);
    }

    @Test
    void ac2_endedClearsThePosition_andARewatchBringsItBack() {
        UUID user = UUID.randomUUID();
        UUID video = video();
        save(user, video, 3000, 3000, false, ago(4000));
        save(user, video, 3540, 3540, true, ago(4000));
        assertThat(row(user, video)).containsEntry("position_s", null).containsEntry("finished", true)
                .containsEntry("played_s", 0);
        assertThat(store.resume(user, video, DAYS)).isEqualTo(new Resume(null, 0));

        save(user, video, 30, 0, false, ago(40));
        assertThat(row(user, video)).containsEntry("position_s", 30).containsEntry("finished", false);
    }

    @Test
    void ac3_after7DaysNoResumePoint_andThePlayedTimeStartsAgain() {
        UUID user = UUID.randomUUID();
        UUID video = video();
        save(user, video, 900, 0, false, null);
        sql.update("UPDATE watch_history SET played_s = 900, version = version + 1 WHERE user_id = ?", user);
        lastWatched(user, video, ago(8 * 86_400));
        assertThat(store.resume(user, video, DAYS)).isEqualTo(new Resume(null, 0));
        assertThat(store.page(user, null, true, null, 15, DAYS)).as("not in Continue watching").isEmpty();
        assertThat(store.page(user, null, false, null, 15, DAYS)).hasSize(1).first()
                .extracting(Entry::resumePositionSec).isNull();

        save(user, video, 920, 920, false, ago(20));
        assertThat(played(user, video)).as("the old 900 counts as 0").isBetween(19, 21);
        assertThat(store.resume(UUID.randomUUID(), video, DAYS)).isEqualTo(new Resume(null, 0));
    }

    @Test
    void ac7_40EntriesPageAs15_15_10() {
        UUID user = UUID.randomUUID();
        UUID vendor = vendor("Pager");
        List<UUID> videos = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            UUID video = video(vendor, "Paged " + i, "AVAILABLE");
            videos.add(video);
            save(user, video, 10, 0, false, null);
            lastWatched(user, video, ago(100L * i));
        }
        List<Integer> sizes = new ArrayList<>();
        List<UUID> seen = new ArrayList<>();
        After after = null;
        List<Entry> page;
        do {
            page = store.page(user, null, false, after, 15, DAYS);
            sizes.add(page.size());
            page.forEach(entry -> seen.add(entry.videoId()));
            after = page.isEmpty() ? null : new After(page.getLast().lastWatchedAt(), page.getLast().videoId());
        } while (page.size() == 15);
        assertThat(sizes).containsExactly(15, 15, 10);
        assertThat(seen).as("newest first, no duplicates").containsExactlyElementsOf(videos);
        assertThat(new HashSet<>(seen)).hasSize(40);
        Entry first = store.page(user, null, false, null, 1, DAYS).get(0);
        assertThat(first.title()).isEqualTo("Paged 0");
        assertThat(first.channelName()).isEqualTo("Pager");
        assertThat(first.durationSec()).isEqualTo(3540);
        assertThat(first.viewCount()).isEqualTo(5);
        assertThat(first.resumePositionSec()).isEqualTo(10);
    }

    @Test
    void ac4_ac6_searchTitleOrChannel_continueWatching_andOnlyAvailableVideos() {
        UUID user = UUID.randomUUID();
        UUID java = video(vendor("Kim Films"), "Learn JAVA fast", "AVAILABLE");
        UUID channel = video(vendor("Java Academy"), "Streams", "AVAILABLE");
        UUID other = video(vendor("Kim Films"), "Spring Boot", "AVAILABLE");
        UUID gone = video(vendor("Kim Films"), "Java gone", "DELETED");
        UUID finished = video(vendor("X"), "Finished 100%_one", "AVAILABLE");
        for (UUID video : List.of(java, channel, other, gone)) {
            save(user, video, 5, 0, false, null);
        }
        save(user, finished, 5, 0, true, null);

        assertThat(store.page(user, "java", false, null, 15, DAYS)).extracting(Entry::videoId)
                .containsExactlyInAnyOrder(java, channel);
        assertThat(store.page(user, null, false, null, 15, DAYS)).extracting(Entry::videoId)
                .as("AC-6: the deleted video is not shown").doesNotContain(gone).hasSize(4);
        assertThat(store.page(user, null, true, null, 15, DAYS)).extracting(Entry::videoId)
                .containsExactlyInAnyOrder(java, channel, other);
        assertThat(store.page(user, "%_", false, null, 15, DAYS)).extracting(Entry::videoId)
                .containsExactly(finished);
        assertThat(store.page(user, "0_o", false, null, 15, DAYS)).as("_ matches only itself").isEmpty();
        assertThat(store.page(UUID.randomUUID(), null, false, null, 15, DAYS)).isEmpty();
    }

    @Test
    void ac5_removeOne_andClearAllInBatches() {
        UUID user = UUID.randomUUID();
        UUID video = video();
        sql.update("UPDATE videos SET view_count = 77, version = version + 1 WHERE id = ?", video);
        save(user, video, 5, 0, false, null);
        assertThat(store.remove(user, video)).isEqualTo(1);
        assertThat(store.remove(user, video)).isZero();
        assertThat(store.resume(user, video, DAYS)).isEqualTo(new Resume(null, 0));

        UUID many = UUID.randomUUID();
        UUID vendor = vendor("Bulk");
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < 2500; i++) {
            rows.add(new Object[] {UUID.randomUUID(), vendor, "Bulk " + i, "bt" + i + many, "bd" + i + many});
        }
        sql.batchUpdate("INSERT INTO videos (id, vendor_id, status, title, description, title_key, description_key,"
                + " file_size, width, height) VALUES (?, ?, 'AVAILABLE', ?, 'd', ?, ?, 1, 1280, 720)", rows);
        sql.batchUpdate("INSERT INTO watch_history (user_id, video_id, last_watched_at) VALUES (?, ?, now())",
                rows.stream().map(r -> new Object[] {many, r[0]}).toList());
        save(many, video, 5, 0, false, null);
        assertThat(store.clear(many)).isEqualTo(2501);
        assertThat(store.clear(many)).isZero();
        assertThat(sql.queryForObject("SELECT view_count FROM videos WHERE id = ?", Long.class, video))
                .as("views stay").isEqualTo(77);
        assertThat(HistoryStore.like("a\\b%c_d")).isEqualTo("a\\\\b\\%c\\_d");
    }
}
