package com.sparta.video.watch;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.transaction.PlatformTransactionManager;

import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.platform.jobs.JobContext;
import com.sparta.video.TestAws;
import com.sparta.video.delete.CdnInvalidation;
import com.sparta.video.delete.DeleteGauge;
import com.sparta.video.delete.DeleteJob;
import com.sparta.video.delete.DeleteSettings;
import com.sparta.video.delete.DeleteStore;
import com.sparta.video.processing.MediaFiles;
import com.sparta.video.upload.RawStorage;

import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * The job video.delete-jobs on the whole Video with LocalStack S3 (VID-16 step 2: AC-1's end, AC-2, AC-4's raw file,
 * AC-5, AC-6). The test holds the job's lease, so the scheduler leaves the rows to the runs called here.
 */
class DeleteJobTest extends WatchApiSupport {

    @Autowired
    DeleteJob job;

    @Autowired
    DeleteStore store;

    @Autowired
    RawStorage raw;

    @Autowired
    MediaFiles media;

    @Autowired
    CdnInvalidation cdn;

    @Autowired
    PlatformTransactionManager transactions;

    @Autowired
    DeleteSettings settings;

    @Autowired
    DeleteGauge gauge;

    @Autowired
    DataSource dataSource;

    S3Client s3;
    ManagedChannel channel;

    @BeforeEach
    void open() {
        DeleteApiTest.holdTheLease(sql);
        sql.update("DELETE FROM delete_jobs");   // other tests' rows: each test counts its own
        s3 = TestAws.s3(aws);
        channel = InProcessChannelBuilder.forName(SERVER).build();
    }

    @AfterEach
    void close() {
        s3.close();
        channel.shutdownNow();
    }

    /** A run as the scheduler makes it. */
    static final JobContext RUN = new JobContext() {
        @Override
        public String jobName() {
            return "video.delete-jobs";
        }

        @Override
        public boolean shouldStop() {
            return false;
        }

        @Override
        public void reportProgress(long rows) {
            // counted by the scheduler only
        }
    };

    void deleteByTheVendor(UUID vendor, UUID video) {
        given().port(port).contentType("application/json").header("Idempotency-Key", UUID.randomUUID().toString())
                .header("X-User-Id", vendor.toString()).header("X-Role", "VENDOR")
                .body("{\"reportToSuperAdmin\":false}").post("/v1/videos/" + video + "/delete").then().statusCode(202);
    }

    void put(String bucket, String key) {
        s3.putObject(r -> r.bucket(bucket).key(key), RequestBody.fromBytes(new byte[2]));
    }

    /** The video's files: the raw upload, 1,005 segments (two delete batches) and the card image. */
    void files(UUID video) {
        put(TestAws.RAW_BUCKET, RawStorage.sourceKey(video));
        put(TestAws.RAW_BUCKET, RawStorage.thumbnailKey(video, "jpg"));
        for (int i = 0; i < 1_005; i++) {
            put(TestAws.MEDIA_BUCKET, MediaFiles.streamsPrefix(video) + "720p/seg" + i + ".ts");
        }
        put(TestAws.MEDIA_BUCKET, MediaFiles.thumbnailsPrefix(video) + "1.jpg");
    }

    List<String> keys(String bucket, String prefix) {
        List<String> keys = new ArrayList<>();
        s3.listObjectsV2Paginator(r -> r.bucket(bucket).prefix(prefix)).contents().forEach(o -> keys.add(o.key()));
        return keys;
    }

    String status(UUID video) {
        return sql.queryForObject("SELECT status FROM videos WHERE id = ?", String.class, video);
    }

    List<Map<String, Object>> jobRow(UUID video) {
        return sql.queryForList("SELECT attempts, last_error, extract(epoch FROM next_try_at - now()) AS wait"
                + " FROM delete_jobs WHERE video_id = ?", video);
    }

    double deletes(String result) {
        var counter = meters.find("video.delete").tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    void due(UUID video) {
        sql.update("UPDATE delete_jobs SET next_try_at = now() WHERE video_id = ?", video);
    }

    @Test
    void ac1_theFilesGo_thenTheTombstone() {
        UUID vendor = vendor();
        UUID video = video(vendor, "AVAILABLE");
        files(video);
        deleteByTheVendor(vendor, video);
        double done = deletes("done");

        job.run(RUN);

        assertThat(keys(TestAws.RAW_BUCKET, "raw/" + video + "/")).isEmpty();
        assertThat(keys(TestAws.MEDIA_BUCKET, MediaFiles.streamsPrefix(video))).isEmpty();
        assertThat(keys(TestAws.MEDIA_BUCKET, MediaFiles.thumbnailsPrefix(video))).isEmpty();
        assertThat(status(video)).isEqualTo("DELETED");
        assertThat(jobRow(video)).isEmpty();
        assertThat(deletes("done")).isEqualTo(done + 1);

        job.run(RUN);   // nothing left: the tombstone stays as it is
        assertThat(status(video)).isEqualTo("DELETED");
    }

    @Test
    void ac2_s3FailingThreeTimes_isDeleteFailed_stillHidden(CapturedOutput output) {
        MediaFiles failing = new MediaFiles(s3, new MediaFiles.Bucket(TestAws.MEDIA_BUCKET)) {
            @Override
            public boolean deleteVideo(UUID videoId) {
                return false;
            }
        };
        DeleteJob failingJob = new DeleteJob(store, raw, failing, cdn, transactions, settings, meters);
        UUID vendor = vendor();
        UUID video = video(vendor, "AVAILABLE");
        deleteByTheVendor(vendor, video);
        double retries = deletes("retry");
        double failed = deletes("failed");

        failingJob.run(RUN);
        Map<String, Object> first = jobRow(video).getFirst();
        assertThat(((Number) first.get("attempts")).intValue()).isEqualTo(1);
        assertThat(first.get("last_error")).isEqualTo("MEDIA_NOT_DELETED");
        assertThat(((Number) first.get("wait")).doubleValue()).as("60 s before try 2").isBetween(55.0, 60.5);
        failingJob.run(RUN);
        assertThat(((Number) jobRow(video).getFirst().get("attempts")).intValue()).as("not due yet").isEqualTo(1);

        due(video);
        failingJob.run(RUN);
        Map<String, Object> second = jobRow(video).getFirst();
        assertThat(((Number) second.get("attempts")).intValue()).isEqualTo(2);
        assertThat(((Number) second.get("wait")).doubleValue()).as("300 s before try 3").isBetween(295.0, 300.5);

        due(video);
        failingJob.run(RUN);
        assertThat(status(video)).isEqualTo("DELETE_FAILED");
        assertThat(jobRow(video)).isEmpty();
        assertThat(deletes("retry")).isEqualTo(retries + 2);
        assertThat(deletes("failed")).isEqualTo(failed + 1);
        assertThat(output.getOut()).contains("video.delete_failed").contains("MEDIA_NOT_DELETED");

        var customer = as(UUID.randomUUID(), "CUSTOMER", channel);
        assertThat(catchThrowableOfType(StatusRuntimeException.class,
                () -> customer.getWatchVideo(IdRequest.newBuilder().setId(video.toString()).build())).getStatus()
                .getCode()).as("still hidden").isEqualTo(Status.Code.FAILED_PRECONDITION);
    }

    @Test
    void ac4_aPreparingVideosRawFile_isGone() {
        UUID vendor = vendor();
        UUID video = video(vendor, "PREPARING");
        put(TestAws.RAW_BUCKET, RawStorage.sourceKey(video));
        put(TestAws.RAW_BUCKET, RawStorage.thumbnailKey(video, "png"));
        deleteByTheVendor(vendor, video);
        assertThat(status(video)).isEqualTo("DELETING");

        job.run(RUN);

        assertThat(keys(TestAws.RAW_BUCKET, "raw/" + video + "/")).isEmpty();
        assertThat(status(video)).isEqualTo("DELETED");
    }

    @Test
    void ac5_historyAndViewRows_areGone_othersStay() {
        UUID vendor = vendor();
        UUID video = video(vendor, "AVAILABLE");
        UUID kept = video(vendor, "AVAILABLE");
        UUID customer = UUID.randomUUID();
        for (UUID v : List.of(video, kept)) {
            sql.update("INSERT INTO watch_history (user_id, video_id, position_s, played_s, last_watched_at)"
                    + " VALUES (?, ?, 30, 30, now())", customer, v);
            sql.update("INSERT INTO views (user_id, video_id, last_counted_at) VALUES (?, ?, now())", customer, v);
        }
        deleteByTheVendor(vendor, video);

        job.run(RUN);

        assertThat(sql.queryForObject("SELECT count(*) FROM watch_history WHERE video_id = ?", Long.class, video))
                .isZero();
        assertThat(sql.queryForObject("SELECT count(*) FROM views WHERE video_id = ?", Long.class, video)).isZero();
        assertThat(sql.queryForObject("SELECT count(*) FROM watch_history WHERE video_id = ?", Long.class, kept))
                .isEqualTo(1);
        assertThat(sql.queryForObject("SELECT count(*) FROM views WHERE video_id = ?", Long.class, kept)).isEqualTo(1);
    }

    @Test
    void ac6_aRowAPodStillHolds_isSkipped_andFinishedOnceItDies() throws Exception {
        UUID vendor = vendor();
        UUID video = video(vendor, "AVAILABLE");
        deleteByTheVendor(vendor, video);
        UUID other = video(vendor, "AVAILABLE");
        deleteByTheVendor(vendor, other);

        try (Connection pod = dataSource.getConnection()) {   // a pod mid-row: its transaction holds the lock
            pod.setAutoCommit(false);
            try (PreparedStatement lock = pod.prepareStatement(
                    "SELECT video_id FROM delete_jobs WHERE video_id = ? FOR UPDATE")) {
                lock.setObject(1, video);
                lock.executeQuery().close();
            }
            job.run(RUN);
            assertThat(status(video)).as("held by the other pod: skipped").isEqualTo("DELETING");
            assertThat(status(other)).as("the run goes on with the others").isEqualTo("DELETED");
            pod.rollback();   // the pod dies: its lock ends, the row is as it was
        }

        job.run(RUN);
        assertThat(status(video)).isEqualTo("DELETED");
        assertThat(jobRow(video)).isEmpty();
    }

    @Test
    void aRowLeftAfterATry_isFinished_andTheGaugeCountsTheRows() {
        UUID vendor = vendor();
        UUID video = video(vendor, "AVAILABLE");
        deleteByTheVendor(vendor, video);
        sql.update("UPDATE delete_jobs SET attempts = 2, last_error = 'MEDIA_NOT_DELETED' WHERE video_id = ?", video);

        gauge.count();
        assertThat(meters.get("video.delete.jobs.pending").gauge().value()).isEqualTo(1.0);

        job.run(RUN);
        assertThat(status(video)).isEqualTo("DELETED");
        gauge.count();
        assertThat(meters.get("video.delete.jobs.pending").gauge().value()).isZero();
    }

    @Test
    void theJobsNameAndRate() {
        assertThat(job.name()).isEqualTo("video.delete-jobs");
        assertThat(job.cron()).as("every 10 s").isEqualTo("*/10 * * * * *");
    }
}
