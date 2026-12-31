package com.sparta.video.upload;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.assertj.core.data.TemporalUnitWithinOffset;
import org.junit.jupiter.api.Test;

import com.sparta.video.TestAws;

import io.restassured.response.Response;

import software.amazon.awssdk.core.sync.RequestBody;

/** POST …/pause, POST …/resume and DELETE /v1/uploads/{uploadId} on the whole Video (VID-05, AC-1 to AC-5). */
class PauseCancelApiTest extends UploadApiSupport {

    static final int FIRST = 5 * 1024 * 1024;
    static final int LAST = 1000;

    record Started(UUID uploadId, UUID videoId, String credential) {

        String hash() {
            return UploadCredentials.hash(credential);
        }
    }

    /** A started upload of FIRST + LAST bytes, with its thumbnail in S3 as the browser would PUT it. */
    Started started() {
        Map<String, Object> body = new HashMap<>(form("Pause " + UUID.randomUUID(), "pause " + UUID.randomUUID()));
        body.put("file", Map.of("fileName", "a.mp4", "contentType", "video/mp4", "sizeBytes", FIRST + LAST, "width",
                1280, "height", 720));
        Response reply = start(vendor("ACTIVE", true), body);
        reply.then().statusCode(201);
        UUID videoId = UUID.fromString(reply.path("videoId"));
        s3.putObject(r -> r.bucket(TestAws.RAW_BUCKET).key(RawStorage.thumbnailKey(videoId, "jpg")),
                RequestBody.fromBytes(new byte[10]));
        return new Started(UUID.fromString(reply.path("uploadId")), videoId, reply.path("uploadCredential"));
    }

    Response partUrls(Started upload, int partNumber, int bytes) {
        return given().port(port).contentType("application/json").header("X-Upload-Token", upload.credential())
                .body(Map.of("parts", List.of(Map.of("partNumber", partNumber, "sizeBytes", bytes))))
                .post("/v1/uploads/" + upload.uploadId() + "/part-urls");
    }

    /** A part sent as the browser does; its ETag. */
    String upload(Started upload, int partNumber, int bytes) throws Exception {
        List<Map<String, Object>> urls = partUrls(upload, partNumber, bytes).then().statusCode(200).extract()
                .path("urls");
        HttpResponse<Void> put = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create((String) urls.get(0).get("url"))).PUT(HttpRequest.BodyPublishers.ofByteArray(
                        new byte[bytes])).build(), HttpResponse.BodyHandlers.discarding());
        assertThat(put.statusCode()).isEqualTo(200);
        return put.headers().firstValue("ETag").orElseThrow();
    }

    Response call(String method, Started upload, String path) {
        return given().port(port).header("X-Upload-Token", upload.credential())
                .request(method, "/v1/uploads/" + upload.uploadId() + path);
    }

    Response pause(Started upload) {
        return call("POST", upload, "/pause");
    }

    Response resume(Started upload) {
        return call("POST", upload, "/resume");
    }

    Response cancel(Started upload) {
        return call("DELETE", upload, "");
    }

    long ttlSec(Started upload) {
        return redis.getExpire(UploadCredentials.key(upload.hash()), TimeUnit.SECONDS);
    }

    String status(Started upload) {
        return sql.queryForObject("SELECT status FROM videos WHERE id = ?", String.class, upload.videoId());
    }

    boolean thumbnailThere(Started upload) {
        return !s3.listObjectsV2(r -> r.bucket(TestAws.RAW_BUCKET).prefix("raw/" + upload.videoId() + "/thumbnail"))
                .contents().isEmpty();
    }

    static TemporalUnitWithinOffset within() {
        return new TemporalUnitWithinOffset(2, ChronoUnit.SECONDS);
    }

    @Test
    void ac1_pausedThenResumed_theUploadGoesOnFromItsParts() throws Exception {
        Started upload = started();
        String e1 = upload(upload, 1, FIRST);

        Response paused = pause(upload);
        paused.then().statusCode(200).body("status", equalTo("PAUSED")).body("partsStored", equalTo(List.of(1)));
        assertThat(((Number) paused.path("bytesStored")).longValue()).isEqualTo(FIRST);
        Instant pausedAt = Instant.parse(paused.path("pausedAt"));
        assertThat(Instant.parse(paused.path("autoDeleteAt"))).isCloseTo(pausedAt.plus(Duration.ofMinutes(20)),
                within());
        assertThat(ttlSec(upload)).as("D138 a: the credential lives as long as the pause").isBetween(1195L, 1200L);
        refused(partUrls(upload, 2, LAST), 409, "UPLOAD_NOT_ACTIVE");
        assertThat(Instant.parse(pause(upload).then().statusCode(200).extract().path("pausedAt")))
                .as("a repeat keeps the first time").isEqualTo(pausedAt);

        resume(upload).then().statusCode(200).body("status", equalTo("UPLOADING"))
                .body("partsStored", equalTo(List.of(1))).body("pausedAt", nullValue());
        assertThat(ttlSec(upload)).isBetween(895L, 900L);
        String e2 = upload(upload, 2, LAST);   // only the missing part
        given().port(port).contentType("application/json").header("X-Upload-Token", upload.credential())
                .body(Map.of("parts", List.of(Map.of("partNumber", 1, "etag", e1, "sizeBytes", FIRST),
                        Map.of("partNumber", 2, "etag", e2, "sizeBytes", LAST))))
                .post("/v1/uploads/" + upload.uploadId() + "/complete").then().statusCode(202);

        refused(pause(upload), 410, "UPLOAD_ENDED");    // completed
        refused(resume(upload), 410, "UPLOAD_ENDED");
        refused(cancel(upload), 409, "INVALID_STATE");
        assertThat(thumbnailThere(upload)).as("the Worker still needs it").isTrue();
    }

    @Test
    void ac2_resumeAfterANetworkLoss() throws Exception {
        Started upload = started();
        upload(upload, 1, FIRST);
        sql.update("UPDATE uploads SET last_activity_at = now() - interval '3 minutes', version = version + 1"
                + " WHERE id = ?", upload.uploadId());   // no call while the network was gone
        Response resumed = resume(upload);
        resumed.then().statusCode(200).body("status", equalTo("UPLOADING")).body("partsStored", equalTo(List.of(1)));
        assertThat(Instant.parse(resumed.path("autoDeleteAt"))).isCloseTo(Instant.now().plus(Duration.ofMinutes(10)),
                within());
    }

    @Test
    void ac3_ac4_ac5_cancelDeletesEverything_andIsSafeToRepeat() throws Exception {
        Started upload = started();
        upload(upload, 1, FIRST);
        String s3UploadId = sql.queryForObject("SELECT s3_upload_id FROM uploads WHERE id = ?", String.class,
                upload.uploadId());
        double before = meters.counter("video.upload.ended", "reason", "cancel").count();

        cancel(upload).then().statusCode(202).body("uploadId", equalTo(upload.uploadId().toString()))
                .body("status", equalTo("CANCELLED")).body("bytesStored", equalTo(0))
                .body("partsStored", equalTo(List.of()));
        assertThat(status(upload)).isEqualTo("UPLOAD_ENDED");
        assertThat(sql.queryForObject("SELECT count(*) FROM uploads WHERE id = ?", Long.class, upload.uploadId()))
                .isZero();
        assertThat(openUploads()).doesNotContain(s3UploadId);
        assertThat(thumbnailThere(upload)).isFalse();
        assertThat(redis.opsForHash().get(UploadCredentials.key(upload.hash()), "ended")).isEqualTo("CANCELLED");
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id = ?", Long.class,
                upload.videoId())).as("no notice").isZero();
        refused(partUrls(upload, 2, LAST), 410, "UPLOAD_ENDED");
        assertThat(output.getAll()).contains("upload.cancelled").doesNotContain(upload.credential());

        refused(resume(upload), 410, "UPLOAD_ENDED");   // AC-4
        refused(pause(upload), 410, "UPLOAD_ENDED");
        cancel(upload).then().statusCode(202).body("status", equalTo("CANCELLED"));   // AC-5
        assertThat(meters.counter("video.upload.ended", "reason", "cancel").count() - before).isEqualTo(1);

        redis.delete(UploadCredentials.key(upload.hash()));   // its 10 minutes passed
        refused(cancel(upload), 401, "UPLOAD_CREDENTIAL_INVALID");
    }

    @Test
    void aPausedUploadCanBeCancelled() {
        Started upload = started();
        pause(upload).then().statusCode(200);
        cancel(upload).then().statusCode(202).body("status", equalTo("CANCELLED"));
        assertThat(status(upload)).isEqualTo("UPLOAD_ENDED");
    }

    @Test
    void theSweeperWasFirst() {
        Started upload = started();
        // The sweeper's conditional update came first (VID-06); it removes the row and S3 itself.
        sql.update("UPDATE videos SET status = 'UPLOAD_ENDED', version = version + 1 WHERE id = ?", upload.videoId());
        cancel(upload).then().statusCode(202).body("status", equalTo("ENDED"));
        assertThat(sql.queryForObject("SELECT count(*) FROM uploads WHERE id = ?", Long.class, upload.uploadId()))
                .as("left to the sweeper").isOne();
        assertThat(thumbnailThere(upload)).isTrue();

        sql.update("DELETE FROM uploads WHERE id = ?", upload.uploadId());   // the sweeper finished, not marked yet
        cancel(upload).then().statusCode(202).body("status", equalTo("ENDED"));
        refused(resume(upload), 410, "UPLOAD_ENDED");
    }

    @Test
    void aCompleteCommittedFirst() {
        Started upload = started();
        sql.update("UPDATE videos SET status = 'PREPARING', version = version + 1 WHERE id = ?", upload.videoId());
        refused(cancel(upload), 409, "INVALID_STATE");          // row still there: the race inside cancel
        assertThat(sql.queryForObject("SELECT count(*) FROM uploads WHERE id = ?", Long.class, upload.uploadId()))
                .isOne();
        assertThat(thumbnailThere(upload)).isTrue();
        sql.update("DELETE FROM uploads WHERE id = ?", upload.uploadId());
        refused(cancel(upload), 409, "INVALID_STATE");          // committed, the credential not marked yet
        refused(pause(upload), 410, "UPLOAD_ENDED");
    }

    @Test
    void anotherUploadsCredential() {
        Started a = started();
        Started b = started();
        for (String method : List.of("POST /pause", "POST /resume", "DELETE ")) {
            String[] m = method.split(" ");
            refused(given().port(port).header("X-Upload-Token", a.credential())
                    .request(m[0], "/v1/uploads/" + b.uploadId() + (m.length > 1 ? m[1] : "")), 401,
                    "UPLOAD_CREDENTIAL_INVALID");
        }
        assertThat(status(b)).isEqualTo("UPLOADING");
    }
}
