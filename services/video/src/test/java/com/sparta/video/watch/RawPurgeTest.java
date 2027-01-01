package com.sparta.video.watch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.sparta.platform.jobs.JobContext;
import com.sparta.platform.jobs.SpartaJob;
import com.sparta.video.TestAws;
import com.sparta.video.processing.ProcessingStore;
import com.sparta.video.processing.RawPurge;
import com.sparta.video.upload.RawStorage;

import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;

/** The job video.purge-raw on the whole Video with LocalStack S3 and back-dated rows (VID-22: AC-1, AC-2). */
class RawPurgeTest extends WatchApiSupport {

    @Autowired
    RawPurge job;

    @Autowired
    ProcessingStore store;

    @Autowired
    RawStorage raw;

    S3Client s3;
    final AtomicLong reported = new AtomicLong();

    /** A run as the scheduler makes it; the rows it reports are kept. */
    final JobContext run = new JobContext() {
        @Override
        public String jobName() {
            return "video.purge-raw";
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

    @BeforeEach
    void open() {
        s3 = TestAws.s3(aws);
        // Other tests' old AVAILABLE videos (the search seed): marked done, so each run here sees only its own.
        sql.update("UPDATE videos SET raw_deleted_at = now(), version = version + 1 WHERE status = 'AVAILABLE' AND raw_deleted_at IS NULL"
                + " AND published_at < now() - interval '1 day'");
    }

    @AfterEach
    void close() {
        s3.close();
    }

    /** A video of {@code status} published {@code days} ago, with its raw files. */
    UUID video(String status, int days) {
        UUID video = video(vendor(), status);
        sql.update("UPDATE videos SET published_at = now() - make_interval(days => ?), version = version + 1"
                + " WHERE id = ?", days, video);
        put(RawStorage.sourceKey(video));
        put(RawStorage.thumbnailKey(video, "jpg"));
        return video;
    }

    void put(String key) {
        s3.putObject(r -> r.bucket(TestAws.RAW_BUCKET).key(key), RequestBody.fromBytes(new byte[2]));
    }

    List<String> rawKeys(UUID video) {
        return s3.listObjectsV2Paginator(r -> r.bucket(TestAws.RAW_BUCKET).prefix("raw/" + video + "/")).contents()
                .stream().map(o -> o.key()).toList();
    }

    boolean marked(UUID video) {
        return sql.queryForObject("SELECT raw_deleted_at IS NOT NULL FROM videos WHERE id = ?", Boolean.class, video);
    }

    @Test
    void ac1_availableFor8Days_itsRawFileGoes() {
        UUID video = video("AVAILABLE", 8);
        long version = sql.queryForObject("SELECT version FROM videos WHERE id = ?", Long.class, video);

        job.run(run);

        assertThat(rawKeys(video)).isEmpty();
        assertThat(marked(video)).isTrue();
        assertThat(sql.queryForObject("SELECT version FROM videos WHERE id = ?", Long.class, video))
                .isEqualTo(version + 1);
        assertThat(sql.queryForObject("SELECT status FROM videos WHERE id = ?", String.class, video))
                .isEqualTo("AVAILABLE");
        assertThat(reported.get()).isEqualTo(1);
    }

    @Test
    void ac2_sixDaysOld_orRejected_keepTheirRawFiles() {
        UUID young = video("AVAILABLE", 6);
        UUID rejected = video("REJECTED", 30);

        job.run(run);

        assertThat(rawKeys(young)).hasSize(2);
        assertThat(rawKeys(rejected)).hasSize(2);
        assertThat(marked(young)).isFalse();
        assertThat(marked(rejected)).isFalse();
        assertThat(reported.get()).isZero();
    }

    @Test
    void aRawFileAlreadyGone_countsAsDeleted_andASecondRunChangesNothing() {
        UUID video = video(vendor(), "AVAILABLE");
        sql.update("UPDATE videos SET published_at = now() - interval '9 days', version = version + 1"
                + " WHERE id = ?", video);

        job.run(run);
        assertThat(marked(video)).isTrue();

        job.run(run);
        assertThat(reported.get()).isEqualTo(1);
    }

    @Test
    void aFailedDelete_isPassedOver_andDoneTheNextDay() {
        UUID failing = video("AVAILABLE", 10);   // the oldest: first in the walk
        UUID next = video("AVAILABLE", 9);
        RawPurge today = new RawPurge(store, id -> !id.equals(failing) && raw.deleteRaw(id),
                new RawPurge.Retention(7));

        today.run(run);

        assertThat(marked(failing)).isFalse();
        assertThat(rawKeys(failing)).hasSize(2);
        assertThat(marked(next)).as("the run went on").isTrue();

        job.run(run);   // the next day
        assertThat(marked(failing)).isTrue();
        assertThat(rawKeys(failing)).isEmpty();
    }

    @Test
    void twoHundredFiftyDueVideos_inBatchesOf100() {
        List<UUID> due = new ArrayList<>();
        for (int i = 0; i < 250; i++) {
            UUID video = video(vendor(), "AVAILABLE");
            due.add(video);
        }
        sql.update("UPDATE videos SET published_at = now() - interval '8 days', version = version + 1"
                + " WHERE id = ANY (?::uuid[])",
                due.stream().map(UUID::toString).collect(java.util.stream.Collectors.joining(",", "{", "}")));

        job.run(run);

        assertThat(reported.get()).isEqualTo(250);
        assertThat(sql.queryForObject("SELECT count(*) FROM videos WHERE id = ANY (?::uuid[])"
                + " AND raw_deleted_at IS NOT NULL", Long.class,
                due.stream().map(UUID::toString).collect(java.util.stream.Collectors.joining(",", "{", "}"))))
                .isEqualTo(250);
    }

    @Test
    void theJobsNameAndCron_andTheSetting() throws Exception {
        Method method = RawPurge.class.getMethod("run", JobContext.class);
        SpartaJob annotation = method.getAnnotation(SpartaJob.class);
        assertThat(annotation.name()).isEqualTo("video.purge-raw");
        assertThat(annotation.cron()).isEqualTo("${sparta.purge.daily-cron}");
        assertThat(new RawPurge.Retention(7).kept()).hasDays(7);
        assertThatThrownBy(() -> new RawPurge.Retention(0)).hasMessageContaining("at least 1");
        assertThatThrownBy(() -> new RawPurge.Retention(null)).hasMessageContaining("at least 1");
    }
}
