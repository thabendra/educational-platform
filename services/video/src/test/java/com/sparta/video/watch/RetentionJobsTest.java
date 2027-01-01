package com.sparta.video.watch;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.sparta.platform.jobs.JobContext;
import com.sparta.platform.jobs.PurgeRegistration;
import com.sparta.platform.jobs.PurgeRunner;
import com.sparta.platform.jobs.SpartaJob;
import com.sparta.platform.jobs.testing.PurgeChecks;
import com.sparta.video.retention.ClearOldPositions;

/** Video's retention jobs on the whole Video with back-dated rows (VID-24: AC-1 to AC-4). */
class RetentionJobsTest extends WatchApiSupport {

    @Autowired
    List<PurgeRegistration> purges;

    @Autowired
    PurgeRunner runner;

    @Autowired
    ClearOldPositions positions;

    final AtomicLong reported = new AtomicLong();

    /** A run as the scheduler makes it; the rows it reports are kept. */
    JobContext run(String name) {
        return new JobContext() {
            @Override
            public String jobName() {
                return name;
            }

            @Override
            public boolean shouldStop() {
                return false;
            }

            @Override
            public void reportProgress(long rows) {
                reported.addAndGet(rows);
            }
        };
    }

    PurgeRegistration purge(String name) {
        return purges.stream().filter(p -> p.name().equals(name)).findFirst().orElseThrow();
    }

    long runPurge(String name) {
        return runner.run(purge(name), run(name));
    }

    UUID available() {
        return video(vendor(), "AVAILABLE");
    }

    /** A History entry of a new customer, last watched {@code age} ago, with this resume point. */
    UUID history(UUID video, Integer position, int played, Duration age) {
        UUID user = UUID.randomUUID();
        sql.update("INSERT INTO watch_history (user_id, video_id, position_s, played_s, last_watched_at)"
                + " VALUES (?, ?, ?, ?, now() - make_interval(secs => ?))", user, video, position, played,
                age.toSeconds());
        return user;
    }

    void view(UUID video, Duration age) {
        sql.update("INSERT INTO views (user_id, video_id, last_counted_at) VALUES (?, ?, now() - make_interval(secs"
                + " => ?))", UUID.randomUUID(), video, age.toSeconds());
    }

    UUID processingJob(Duration age, String status) {
        UUID job = UUID.randomUUID();
        sql.update("INSERT INTO processing_jobs (id, video_id, attempt, status, created_at)"
                + " VALUES (?, ?, 1, ?, now() - make_interval(secs => ?))", job, available(), status,
                age.toSeconds());
        return job;
    }

    boolean historyThere(UUID user) {
        return sql.queryForObject("SELECT count(*) FROM watch_history WHERE user_id = ?", Long.class, user) == 1;
    }

    Map<String, Object> entry(UUID user) {
        return sql.queryForMap("SELECT position_s, played_s, version FROM watch_history WHERE user_id = ?", user);
    }

    @Test
    void ac1_historyOf91DaysGoes_89DaysStays() {
        UUID video = available();
        UUID old = history(video, 30, 40, Duration.ofDays(91));
        UUID young = history(video, 30, 40, Duration.ofDays(89));

        runPurge("video.purge-history");

        assertThat(historyThere(old)).isFalse();
        assertThat(historyThere(young)).isTrue();
    }

    @Test
    void ac2_aPositionOf8DaysIsCleared_theEntryStays() {
        UUID video = available();
        UUID old = history(video, 120, 150, Duration.ofDays(8));
        UUID young = history(video, 60, 70, Duration.ofDays(6));
        UUID playedOnly = history(video, null, 25, Duration.ofDays(9));   // ended, played time left (CR-20)
        long version = ((Number) entry(old).get("version")).longValue();

        positions.run(run("video.clear-old-positions"));

        assertThat(entry(old)).containsEntry("position_s", null).containsEntry("played_s", 0);
        assertThat(((Number) entry(old).get("version")).longValue()).isEqualTo(version + 1);
        assertThat(entry(playedOnly)).containsEntry("played_s", 0);
        assertThat(entry(young)).containsEntry("position_s", 60).containsEntry("played_s", 70);
        assertThat(sql.queryForObject("SELECT last_watched_at < now() - interval '7 days' FROM watch_history"
                + " WHERE user_id = ?", Boolean.class, old)).as("the History entry keeps its date").isTrue();
    }

    @Test
    void positions_2500RowsInBatches_andASecondRunClearsNothing() {
        UUID video = available();
        sql.update("INSERT INTO watch_history (user_id, video_id, position_s, played_s, last_watched_at)"
                + " SELECT gen_random_uuid(), ?, 10, 12, now() - interval '10 days' - make_interval(secs => g)"
                + " FROM generate_series(1, 2500) g", video);

        positions.run(run("video.clear-old-positions"));
        long first = reported.get();
        positions.run(run("video.clear-old-positions"));

        assertThat(first).isGreaterThanOrEqualTo(2500);
        assertThat(reported.get()).as("a second run").isEqualTo(first);
        assertThat(sql.queryForObject("SELECT count(*) FROM watch_history WHERE video_id = ?"
                + " AND (position_s IS NOT NULL OR played_s > 0)", Long.class, video)).isZero();
        assertThat(sql.queryForObject("SELECT count(*) FROM watch_history WHERE video_id = ?", Long.class, video))
                .isEqualTo(2500);
    }

    @Test
    void ac3_viewsOf25HoursGo_23HoursStay() {
        UUID oldVideo = available();
        UUID youngVideo = available();
        view(oldVideo, Duration.ofHours(25));
        view(youngVideo, Duration.ofHours(23));

        runPurge("video.purge-views");

        assertThat(sql.queryForObject("SELECT count(*) FROM views WHERE video_id = ?", Long.class, oldVideo))
                .isZero();
        assertThat(sql.queryForObject("SELECT count(*) FROM views WHERE video_id = ?", Long.class, youngVideo))
                .isEqualTo(1);
    }

    @Test
    void ac4_processingJobsOf31DaysGo_whateverTheirStatus_29DaysStay() {
        UUID done = processingJob(Duration.ofDays(31), "DONE");
        UUID stuck = processingJob(Duration.ofDays(31), "QUEUED");
        UUID young = processingJob(Duration.ofDays(29), "FAILED");

        runPurge("video.purge-processing-jobs");

        assertThat(sql.queryForList("SELECT id FROM processing_jobs WHERE id IN (?, ?, ?)", UUID.class, done, stuck,
                young)).containsExactly(young);
        assertThat(sql.queryForObject("SELECT count(*) FROM videos", Long.class)).as("videos are kept").isPositive();
    }

    @Test
    void eachPurgeIsIndexed_keepsNewerRows_andHasTheCataloguesRetention() {
        Map<String, Consumer<Duration>> writers = Map.of(
                "watch_history", age -> history(available(), 5, 5, age),
                "views", age -> view(available(), age),
                "processing_jobs", age -> processingJob(age, "DONE"));
        List<PurgeRegistration> mine = purges.stream().filter(p -> writers.containsKey(p.table())).toList();

        assertThat(mine).extracting(PurgeRegistration::name).containsExactlyInAnyOrder("video.purge-history",
                "video.purge-views", "video.purge-processing-jobs");
        for (PurgeRegistration purge : mine) {
            PurgeChecks.assertIndexed(sql, purge);
            PurgeChecks.assertNewerRowsStay(sql, runner, purge, writers.get(purge.table()));
        }
        assertThat(purge("video.purge-history").retention()).isEqualTo(Duration.ofDays(90));
        assertThat(purge("video.purge-views").retention()).isEqualTo(Duration.ofHours(24));
        assertThat(purge("video.purge-processing-jobs").retention()).isEqualTo(Duration.ofDays(30));
        assertThat(mine).extracting(PurgeRegistration::extraCondition).containsOnly("");
    }

    @Test
    void thePositionsJobsNameAndCron_andItsIndex() throws Exception {
        Method method = ClearOldPositions.class.getMethod("run", JobContext.class);
        SpartaJob annotation = method.getAnnotation(SpartaJob.class);
        assertThat(annotation.name()).isEqualTo("video.clear-old-positions");
        assertThat(annotation.cron()).isEqualTo("${sparta.purge.daily-cron}");
        assertThat(sql.queryForObject("SELECT indexdef FROM pg_indexes WHERE indexname = 'watch_history_position_idx'",
                String.class)).contains("(last_watched_at)").contains("position_s IS NOT NULL");
    }
}
