package com.sparta.video.watch;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.sparta.video.TestAws;
import com.sparta.video.delete.DeleteJob;
import com.sparta.video.processing.MediaFiles;
import com.sparta.video.upload.RawStorage;

import io.restassured.response.Response;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * Delete again on the whole Video with LocalStack S3 (VID-17: AC-1 to AC-3). The test holds the job's lease, so the
 * scheduler leaves the rows to the runs called here.
 */
class DeleteAgainTest extends WatchApiSupport {

    @Autowired
    DeleteJob job;

    S3Client s3;

    @BeforeEach
    void open() {
        DeleteApiTest.holdTheLease(sql);
        s3 = TestAws.s3(aws);
    }

    @AfterEach
    void close() {
        s3.close();
    }

    Response again(UUID user, String role, Object videoId) {
        var request = given().port(port);
        if (user != null) {
            request = request.header("X-User-Id", user.toString());
        }
        if (role != null) {
            request = request.header("X-Role", role);
        }
        return request.post("/v1/videos/" + videoId + "/delete-again");
    }

    /** A video whose delete failed: deleted by the vendor (with its video.deleted), then 3 failed tries. */
    UUID failed(UUID vendor) {
        UUID video = video(vendor, "AVAILABLE");
        given().port(port).contentType("application/json").header("Idempotency-Key", UUID.randomUUID().toString())
                .header("X-User-Id", vendor.toString()).header("X-Role", "VENDOR")
                .body("{\"reason\":\"old\",\"reportToSuperAdmin\":false}").post("/v1/videos/" + video + "/delete")
                .then().statusCode(202);
        sql.update("DELETE FROM delete_jobs WHERE video_id = ?", video);
        sql.update("UPDATE videos SET status = 'DELETE_FAILED', version = version + 1 WHERE id = ?", video);
        return video;
    }

    String status(UUID video) {
        return sql.queryForObject("SELECT status FROM videos WHERE id = ?", String.class, video);
    }

    List<Map<String, Object>> jobRow(UUID video) {
        return sql.queryForList("SELECT attempts, last_error, next_try_at <= now() AS due FROM delete_jobs"
                + " WHERE video_id = ?", video);
    }

    long events(UUID video) {
        return sql.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id = ? AND type = 'video.deleted'",
                Long.class, video);
    }

    void put(String bucket, String key) {
        s3.putObject(r -> r.bucket(bucket).key(key), RequestBody.fromBytes(new byte[2]));
    }

    List<String> keys(String bucket, String prefix) {
        return s3.listObjectsV2Paginator(r -> r.bucket(bucket).prefix(prefix)).contents().stream()
                .map(o -> o.key()).toList();
    }

    @Test
    void ac1_aFailedDelete_isDeletingAgain_thenDeleted() {
        UUID vendor = vendor();
        UUID video = failed(vendor);
        put(TestAws.RAW_BUCKET, RawStorage.sourceKey(video));
        put(TestAws.MEDIA_BUCKET, MediaFiles.streamsPrefix(video) + "720p/seg0.ts");
        put(TestAws.MEDIA_BUCKET, MediaFiles.thumbnailsPrefix(video) + "1.jpg");

        again(vendor, "VENDOR", video).then().statusCode(202).body("videoId", equalTo(video.toString()))
                .body("status", equalTo("DELETING"));
        assertThat(status(video)).isEqualTo("DELETING");
        Map<String, Object> row = jobRow(video).getFirst();
        assertThat(((Number) row.get("attempts")).intValue()).isZero();
        assertThat(row.get("due")).isEqualTo(true);
        assertThat(sql.queryForObject("SELECT delete_reason FROM videos WHERE id = ?", String.class, video))
                .as("the first delete's reason stays").isEqualTo("old");

        job.run(DeleteJobTest.RUN);

        assertThat(status(video)).isEqualTo("DELETED");
        assertThat(jobRow(video)).isEmpty();
        assertThat(keys(TestAws.RAW_BUCKET, "raw/" + video + "/")).isEmpty();
        assertThat(keys(TestAws.MEDIA_BUCKET, MediaFiles.streamsPrefix(video))).isEmpty();
        assertThat(keys(TestAws.MEDIA_BUCKET, MediaFiles.thumbnailsPrefix(video))).isEmpty();
    }

    @Test
    void ac2_anyOtherState_isInvalidState() {
        UUID vendor = vendor();
        for (String state : List.of("AVAILABLE", "PREPARING", "REJECTED", "DELETING", "DELETED", "UPLOADING",
                "UPLOAD_ENDED")) {
            UUID video = video(vendor, state);
            Response reply = again(vendor, "VENDOR", video);
            assertThat(reply.statusCode()).as(state).isEqualTo(409);
            DeleteApiTest.refusedWith(reply, 409, "INVALID_STATE");
            assertThat(status(video)).isEqualTo(state);
            assertThat(jobRow(video)).isEmpty();
        }
    }

    @Test
    void ac3_noSecondVideoDeleted_andASecondPressIsInvalidState() {
        UUID vendor = vendor();
        UUID video = failed(vendor);
        assertThat(events(video)).isEqualTo(1);

        again(vendor, "VENDOR", video).then().statusCode(202);
        DeleteApiTest.refusedWith(again(vendor, "VENDOR", video), 409, "INVALID_STATE");

        assertThat(events(video)).as("the listeners ran the first time").isEqualTo(1);
        assertThat(jobRow(video)).hasSize(1);
    }

    @Test
    void aRowStillThere_startsAgainFromZero() {
        UUID vendor = vendor();
        UUID video = failed(vendor);
        sql.update("INSERT INTO delete_jobs (video_id, attempts, next_try_at, last_error)"
                + " VALUES (?, 3, now() + interval '1 hour', 'MEDIA_NOT_DELETED')", video);

        again(vendor, "VENDOR", video).then().statusCode(202);

        Map<String, Object> row = jobRow(video).getFirst();
        assertThat(((Number) row.get("attempts")).intValue()).isZero();
        assertThat(row.get("last_error")).isNull();
        assertThat(row.get("due")).isEqualTo(true);
    }

    @Test
    void anotherVendorsOrAnUnknownVideo_isNotFound_andOnlyAVendor() {
        UUID video = failed(vendor());
        DeleteApiTest.refusedWith(again(vendor(), "VENDOR", video), 404, "NOT_FOUND");
        DeleteApiTest.refusedWith(again(vendor(), "VENDOR", UUID.randomUUID()), 404, "NOT_FOUND");
        DeleteApiTest.refusedWith(again(vendor(), "VENDOR", "nope"), 404, "NOT_FOUND");
        DeleteApiTest.refusedWith(again(UUID.randomUUID(), "CUSTOMER", video), 403, "FORBIDDEN");
        DeleteApiTest.refusedWith(again(null, null, video), 401, "UNAUTHENTICATED");
        assertThat(status(video)).isEqualTo("DELETE_FAILED");
        assertThat(jobRow(video)).isEmpty();
    }
}
