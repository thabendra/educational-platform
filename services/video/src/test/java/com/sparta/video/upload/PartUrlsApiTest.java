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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.sparta.video.upload.UploadCredentials.EndState;

import io.restassured.response.Response;

/** POST /v1/uploads/{uploadId}/part-urls and GET /v1/uploads/{uploadId} on the whole Video (VID-03, AC-1 to AC-8). */
class PartUrlsApiTest extends UploadApiSupport {

    static final long MIB = 1024L * 1024;

    /** A started upload of a 12 MiB file (two parts of 5 MiB and a last one of 2 MiB). */
    record Started(UUID uploadId, UUID videoId, String credential) {

        String hash() {
            return UploadCredentials.hash(credential);
        }
    }

    Started started() {
        Map<String, Object> body = new java.util.HashMap<>(form("Parts " + UUID.randomUUID(), "parts " + UUID
                .randomUUID()));
        body.put("file", Map.of("fileName", "a.mp4", "contentType", "video/mp4", "sizeBytes", 12 * MIB, "width", 1280,
                "height", 720));
        Response reply = start(vendor("ACTIVE", true), body);
        reply.then().statusCode(201);
        return new Started(UUID.fromString(reply.path("uploadId")), UUID.fromString(reply.path("videoId")),
                reply.path("uploadCredential"));
    }

    static Map<String, Object> parts(Object... numberAndSize) {
        List<Map<String, Object>> parts = new java.util.ArrayList<>();
        for (int i = 0; i < numberAndSize.length; i += 2) {
            parts.add(Map.of("partNumber", numberAndSize[i], "sizeBytes", numberAndSize[i + 1]));
        }
        return Map.of("parts", parts);
    }

    Response partUrls(Started upload, String credential, Object body) {
        return given().port(port).contentType("application/json").header("X-Upload-Token", credential).body(body)
                .post("/v1/uploads/" + upload.uploadId() + "/part-urls");
    }

    Response partUrls(Started upload, Object body) {
        return partUrls(upload, upload.credential(), body);
    }

    Response state(UUID uploadId, String credential) {
        return given().port(port).header("X-Upload-Token", credential).get("/v1/uploads/" + uploadId);
    }

    static int put(String url, int bytes) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(url))
                .PUT(HttpRequest.BodyPublishers.ofByteArray(new byte[bytes])).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    long ttl(Started upload) {
        return redis.getExpire(UploadCredentials.key(upload.hash()), TimeUnit.MILLISECONDS);
    }

    @Test
    void ac1_urlsForFourPartsAcceptAPut_andAreTheHeartbeat() throws Exception {
        Started upload = started();
        sql.update("UPDATE uploads SET last_activity_at = now() - interval '5 minutes', version = version + 1"
                + " WHERE id = ?", upload.uploadId());
        redis.expire(UploadCredentials.key(upload.hash()), Duration.ofSeconds(100));
        double before = meters.counter("video.part_urls").count();

        Response reply = partUrls(upload, parts(1, 5 * MIB, 2, 5 * MIB, 3, 1024, 4, 5 * MIB));
        assertThat(reply.statusCode()).as(reply.asString()).isEqualTo(400);   // the small part isn't the highest
        reply = partUrls(upload, parts(1, 5 * MIB, 2, 5 * MIB, 3, 5 * MIB, 4, 1024));
        reply.then().statusCode(200).body("uploadCredentialIdleTtlSec", equalTo(900));
        List<Map<String, Object>> urls = reply.path("urls");
        assertThat(urls).extracting(u -> u.get("partNumber")).containsExactly(1, 2, 3, 4);
        assertThat(urls).allSatisfy(u -> {
            assertThat(u.get("expiresInSec")).isEqualTo(900);
            assertThat((String) u.get("url")).contains("partNumber=").contains("uploadId=")
                    .contains("X-Amz-SignedHeaders=content-length%3Bhost");   // D133 a: the size is signed
        });
        assertThat(put((String) urls.get(0).get("url"), (int) (5 * MIB))).isEqualTo(200);
        assertThat(put((String) urls.get(3).get("url"), 1024)).isEqualTo(200);

        assertThat(ttl(upload)).as("the credential is back to 900 s").isBetween(899_000L, 900_000L);
        Instant activity = sql.queryForObject("SELECT last_activity_at FROM uploads WHERE id = ?", Instant.class,
                upload.uploadId());
        assertThat(activity).isAfter(Instant.now().minusSeconds(30));
        assertThat(meters.counter("video.part_urls").count() - before).isEqualTo(4);
        assertThat(output.getAll()).doesNotContain(upload.credential()).doesNotContain((String) urls.get(0)
                .get("url"));
    }

    @Test
    void ac2_aCredential24HoursOld() {
        Started upload = started();
        redis.opsForHash().put(UploadCredentials.key(upload.hash()), "createdAt",
                Long.toString(Instant.now().minus(Duration.ofHours(24)).toEpochMilli()));
        refused(partUrls(upload, parts(1, 5 * MIB)), 401, "UPLOAD_CREDENTIAL_INVALID");
        refused(state(upload.uploadId(), upload.credential()), 401, "UPLOAD_CREDENTIAL_INVALID");
    }

    @Test
    void ac3_uploadAsCredentialForUploadB() {
        Started a = started();
        Started b = started();
        refused(partUrls(b, a.credential(), parts(1, 5 * MIB)), 401, "UPLOAD_CREDENTIAL_INVALID");
        refused(state(b.uploadId(), a.credential()), 401, "UPLOAD_CREDENTIAL_INVALID");
        refused(given().port(port).contentType("application/json").body(parts(1, 5 * MIB))
                .post("/v1/uploads/" + b.uploadId() + "/part-urls"), 401, "UPLOAD_CREDENTIAL_INVALID");
        refused(state(UUID.randomUUID(), a.credential()), 401, "UPLOAD_CREDENTIAL_INVALID");
        refused(given().port(port).header("X-Upload-Token", a.credential()).get("/v1/uploads/not-a-uuid"), 404,
                "UPLOAD_NOT_FOUND");
    }

    @Test
    void ac4_ac6_aManualPause_andTheStoredParts() throws Exception {
        Started upload = started();
        List<Map<String, Object>> urls = partUrls(upload, parts(1, 5 * MIB, 2, 1000)).then().statusCode(200)
                .extract().path("urls");
        put((String) urls.get(0).get("url"), (int) (5 * MIB));
        put((String) urls.get(1).get("url"), 1000);

        Instant activity = sql.queryForObject("SELECT last_activity_at FROM uploads WHERE id = ?", Instant.class,
                upload.uploadId());
        Response running = state(upload.uploadId(), upload.credential());
        running.then().statusCode(200).body("uploadId", equalTo(upload.uploadId().toString()))
                .body("status", equalTo("UPLOADING")).body("partsStored", equalTo(List.of(1, 2)))
                .body("pausedAt", nullValue());
        assertThat(((Number) running.path("bytesStored")).longValue()).isEqualTo(5 * MIB + 1000);   // AC-6
        assertThat(Instant.parse(running.path("autoDeleteAt"))).isCloseTo(activity.plus(Duration.ofMinutes(10)),
                within());

        sql.update("UPDATE uploads SET pause_kind = 'MANUAL', paused_at = now(), version = version + 1 WHERE id = ?",
                upload.uploadId());
        refused(partUrls(upload, parts(3, 5 * MIB)), 409, "UPLOAD_NOT_ACTIVE");   // AC-4
        Response paused = state(upload.uploadId(), upload.credential());
        paused.then().statusCode(200).body("status", equalTo("PAUSED"));
        assertThat(Instant.parse(paused.path("autoDeleteAt"))).isCloseTo(Instant.parse(paused.path("pausedAt"))
                .plus(Duration.ofMinutes(20)), within());
    }

    private static org.assertj.core.data.TemporalUnitOffset within() {
        return new org.assertj.core.data.TemporalUnitWithinOffset(1, ChronoUnit.SECONDS);
    }

    @Test
    void ac5_thePartRules() {
        Started upload = started();
        refused(partUrls(upload, parts(1, 5 * MIB, 2, 5 * MIB, 3, 5 * MIB, 4, 5 * MIB, 5, 5 * MIB)), 400,
                "FIELD_INVALID");                                                         // AC-5: 5 at once
        refused(partUrls(upload, Map.of("parts", List.of())), 400, "FIELD_INVALID");
        refused(partUrls(upload, parts(1, 5 * MIB, 1, 5 * MIB)), 400, "FIELD_INVALID");   // a number twice
        refused(partUrls(upload, parts(0, 5 * MIB)), 400, "PART_NUMBER_INVALID");
        refused(partUrls(upload, parts(10_001, 5 * MIB)), 400, "PART_NUMBER_INVALID");
        refused(partUrls(upload, parts(1, 51 * MIB)), 400, "PART_SIZE_INVALID");          // above part-max-bytes
        refused(partUrls(upload, parts(1, 13 * MIB)), 400, "PART_SIZE_INVALID");          // above the whole file
        refused(partUrls(upload, parts(1, 1000, 2, 1000)), 400, "PART_SIZE_INVALID");     // two small parts
        partUrls(upload, parts(7, 1000)).then().statusCode(200);                          // one small, the last
        partUrls(upload, parts(7, 5 * MIB)).then().statusCode(200);                       // asked again: a new URL
    }

    @Test
    void ac7_theSecurityHeaderIsUnder1Kb() {
        Started upload = started();
        assertThat(("X-Upload-Token: " + upload.credential() + "\r\n").getBytes(java.nio.charset.StandardCharsets
                .UTF_8).length).isLessThan(1024);
    }

    @Test
    void ac8_aCompletedUpload_withinAndAfterTheEndedLife() {
        Started upload = started();
        // What complete (VID-04) does: the row goes, the video is PREPARING, the credential ended COMPLETED.
        sql.update("DELETE FROM uploads WHERE id = ?", upload.uploadId());
        sql.update("UPDATE videos SET status = 'PREPARING', version = version + 1 WHERE id = ?", upload.videoId());
        assertThat(credentials.end(upload.hash(), EndState.COMPLETED)).isTrue();

        refused(partUrls(upload, parts(1, 5 * MIB)), 410, "UPLOAD_ENDED");
        Response state = state(upload.uploadId(), upload.credential());
        state.then().statusCode(200).body("status", equalTo("COMPLETED")).body("partsStored", equalTo(List.of()));
        assertThat(((Number) state.path("bytesStored")).longValue()).isEqualTo(12 * MIB);

        redis.delete(UploadCredentials.key(upload.hash()));   // its 10 minutes passed
        refused(partUrls(upload, parts(1, 5 * MIB)), 401, "UPLOAD_CREDENTIAL_INVALID");
    }

    @Test
    void cancelledOrSweptStates() {
        Started cancelled = started();
        credentials.end(cancelled.hash(), EndState.CANCELLED);
        state(cancelled.uploadId(), cancelled.credential()).then().statusCode(200).body("status",
                equalTo("CANCELLED")).body("bytesStored", equalTo(0));

        Started swept = started();   // the sweeper ended it but crashed before marking the credential
        sql.update("DELETE FROM uploads WHERE id = ?", swept.uploadId());
        sql.update("UPDATE videos SET status = 'UPLOAD_ENDED', version = version + 1 WHERE id = ?", swept.videoId());
        state(swept.uploadId(), swept.credential()).then().statusCode(200).body("status", equalTo("ENDED"));
        refused(partUrls(swept, parts(1, 5 * MIB)), 410, "UPLOAD_ENDED");

        Started completed = started();   // completed but crashed before marking the credential (VID-04)
        sql.update("DELETE FROM uploads WHERE id = ?", completed.uploadId());
        sql.update("UPDATE videos SET status = 'PREPARING', version = version + 1 WHERE id = ?",
                completed.videoId());
        state(completed.uploadId(), completed.credential()).then().statusCode(200).body("status",
                equalTo("COMPLETED"));
        refused(partUrls(completed, parts(1, 5 * MIB)), 404, "UPLOAD_NOT_FOUND");
    }
}
