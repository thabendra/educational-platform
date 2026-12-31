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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.sparta.video.TestAws;
import com.sparta.video.upload.UploadCredentials.EndState;

import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;

import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;

/** POST /v1/uploads/{uploadId}/complete on the whole Video, with the outbox sending to LocalStack (VID-04). */
class CompleteApiTest extends UploadApiSupport {

    static final long MIB = 1024L * 1024;
    static final int FIRST = (int) (5 * MIB);
    static final int LAST = 1000;

    record Started(UUID uploadId, UUID videoId, String credential, String title) {

        String hash() {
            return UploadCredentials.hash(credential);
        }
    }

    /** A started upload of a file of these many bytes. */
    Started started(long sizeBytes) {
        String title = "Complete " + UUID.randomUUID();
        Map<String, Object> body = new HashMap<>(form(title, "complete " + UUID.randomUUID()));
        body.put("file", Map.of("fileName", "a.mp4", "contentType", "video/mp4", "sizeBytes", sizeBytes, "width", 1280,
                "height", 720));
        Response reply = start(vendor("ACTIVE", true), body);
        reply.then().statusCode(201);
        return new Started(UUID.fromString(reply.path("uploadId")), UUID.fromString(reply.path("videoId")),
                reply.path("uploadCredential"), title);
    }

    Started started() {
        return started(FIRST + LAST);
    }

    /** Asks a URL for the part and PUTs its bytes, as the browser does; the ETag S3 answered (with its quotes). */
    String upload(Started upload, int partNumber, int bytes) throws Exception {
        List<Map<String, Object>> urls = given().port(port).contentType("application/json")
                .header("X-Upload-Token", upload.credential())
                .body(Map.of("parts", List.of(Map.of("partNumber", partNumber, "sizeBytes", bytes))))
                .post("/v1/uploads/" + upload.uploadId() + "/part-urls").then().statusCode(200).extract().path("urls");
        HttpResponse<Void> put = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create((String) urls.get(0).get("url"))).PUT(HttpRequest.BodyPublishers.ofByteArray(
                        new byte[bytes])).build(), HttpResponse.BodyHandlers.discarding());
        assertThat(put.statusCode()).isEqualTo(200);
        return put.headers().firstValue("ETag").orElseThrow();
    }

    static Map<String, Object> part(int number, String etag, long size) {
        return Map.of("partNumber", number, "etag", etag, "sizeBytes", size);
    }

    Response complete(Started upload, String credential, Object body) {
        var request = given().port(port).contentType("application/json").header("X-Upload-Token", credential);
        return (body == null ? request : request.body(body)).post("/v1/uploads/" + upload.uploadId() + "/complete");
    }

    Response complete(Started upload, Object... parts) {
        return complete(upload, upload.credential(), Map.of("parts", List.of(parts)));
    }

    String status(UUID videoId) {
        return sql.queryForObject("SELECT status FROM videos WHERE id = ?", String.class, videoId);
    }

    long jobs(UUID videoId) {
        return sql.queryForObject("SELECT count(*) FROM processing_jobs WHERE video_id = ?", Long.class, videoId);
    }

    /** The messages on a LocalStack queue that mention this text, waiting up to 20 s for the relay. */
    static List<String> received(String queue, String text) {
        List<String> found = new ArrayList<>();
        try (SqsClient sqs = TestAws.sqs(aws)) {
            String url = sqs.getQueueUrl(q -> q.queueName(queue)).queueUrl();
            Instant until = Instant.now().plusSeconds(20);
            while (found.isEmpty() && Instant.now().isBefore(until)) {
                for (Message m : sqs.receiveMessage(r -> r.queueUrl(url).maxNumberOfMessages(10).waitTimeSeconds(1)
                        .visibilityTimeout(0)).messages()) {
                    if (m.body().contains(text)) {
                        found.add(m.body());
                        sqs.deleteMessage(d -> d.queueUrl(url).receiptHandle(m.receiptHandle()));
                    }
                }
            }
        }
        return found;
    }

    @Test
    void ac1_completeQueuesTheJobAndTellsNotification() throws Exception {
        Started upload = started();
        String e1 = upload(upload, 1, FIRST);
        String e2 = upload(upload, 2, LAST);
        double before = meters.counter("video.upload.completed", "result", "completed").count();

        complete(upload, part(2, e2, LAST), part(1, e1, FIRST)).then().statusCode(202)
                .body("videoId", equalTo(upload.videoId().toString())).body("status", equalTo("PREPARING"));

        assertThat(status(upload.videoId())).isEqualTo("PREPARING");
        assertThat(sql.queryForObject("SELECT count(*) FROM uploads WHERE id = ?", Long.class, upload.uploadId()))
                .isZero();
        Map<String, Object> job = sql.queryForMap("SELECT id, attempt, status FROM processing_jobs WHERE video_id = ?",
                upload.videoId());
        assertThat(job).containsEntry("attempt", 1).containsEntry("status", "QUEUED");
        assertThat(s3.headObject(r -> r.bucket(TestAws.RAW_BUCKET).key(RawStorage.sourceKey(upload.videoId())))
                .contentLength()).isEqualTo(FIRST + LAST);
        assertThat(redis.opsForHash().get(UploadCredentials.key(upload.hash()), "ended")).isEqualTo("COMPLETED");
        assertThat(meters.counter("video.upload.completed", "result", "completed").count() - before).isEqualTo(1);
        assertThat(output.getAll()).contains("upload.completed").doesNotContain(upload.credential());

        List<String> jobs = received(TestAws.JOBS, upload.videoId().toString());
        assertThat(jobs).hasSize(1);
        JsonPath message = JsonPath.from(jobs.get(0));   // the job itself, no envelope
        assertThat(message.getString("jobId")).isEqualTo(job.get("id").toString());
        assertThat(message.getString("videoId")).isEqualTo(upload.videoId().toString());
        assertThat(message.getInt("attempt")).isEqualTo(1);
        assertThat(message.getString("rawKey")).isEqualTo("raw/" + upload.videoId() + "/source.mp4");
        assertThat(message.getString("thumbnailKey")).isEqualTo("raw/" + upload.videoId() + "/thumbnail.jpg");
        assertThat(message.getString("requestId")).isNotBlank();
        List<String> events = received(TestAws.VIDEO_EVENTS_READER, upload.videoId().toString());
        assertThat(events).hasSize(1);
        JsonPath event = JsonPath.from(events.get(0));
        assertThat(event.getString("type")).isEqualTo("video.upload_completed");
        assertThat(event.getString("payload.title")).isEqualTo(upload.title());
        assertThat(event.getString("payload.vendorId")).isNotBlank();
    }

    @Test
    void ac2_aRepeatGetsTheSameReply_withNoSecondJob() throws Exception {
        Started upload = started();
        String e1 = upload(upload, 1, FIRST);
        String e2 = upload(upload, 2, LAST);
        complete(upload, part(1, e1, FIRST), part(2, e2, LAST)).then().statusCode(202);
        double before = meters.counter("video.upload.completed", "result", "repeated").count();

        complete(upload, part(1, e1, FIRST), part(2, e2, LAST)).then().statusCode(202)
                .body("status", equalTo("PREPARING"));
        complete(upload, upload.credential(), Map.of("parts", List.of())).then().statusCode(202);   // the same reply
        assertThat(jobs(upload.videoId())).isEqualTo(1);
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id = ?", Long.class,
                upload.videoId())).isEqualTo(2);
        assertThat(meters.counter("video.upload.completed", "result", "repeated").count() - before).isEqualTo(2);

        redis.delete(UploadCredentials.key(upload.hash()));   // its 10 minutes passed
        refused(complete(upload, part(1, e1, FIRST)), 401, "UPLOAD_CREDENTIAL_INVALID");
    }

    @Test
    void ac3_partsThatDontMatchS3() throws Exception {
        Started upload = started();
        String e1 = upload(upload, 1, FIRST);
        String e2 = upload(upload, 2, LAST);

        Response wrongEtag = complete(upload, part(1, e1, FIRST), part(2, "\"0123456789abcdef\"", LAST));
        refused(wrongEtag, 400, "PARTS_MISMATCH");
        wrongEtag.then().body("error.details.part", equalTo(2));
        complete(upload, part(2, e2, LAST)).then().statusCode(400).body("error.details.part", equalTo(1)); // a gap
        complete(upload, part(1, e1, FIRST), part(2, e2, LAST + 1)).then().statusCode(400)
                .body("error.details.part", equalTo(2));                                                 // its size
        complete(upload, part(1, e1, FIRST)).then().statusCode(400).body("error.code", equalTo("PARTS_MISMATCH"))
                .body("error.details.part", nullValue());                                                     // the total
        assertThat(status(upload.videoId())).isEqualTo("UPLOADING");
        assertThat(jobs(upload.videoId())).isZero();

        complete(upload, part(1, e1.replace("\"", "").toUpperCase(java.util.Locale.ROOT), FIRST), part(2, e2, LAST))
                .then().statusCode(202);   // quotes and case aside
    }

    @Test
    void ac3_aSmallPartThatIsNotTheLast() throws Exception {
        Started upload = started(LAST + FIRST);
        String e1 = upload(upload, 1, LAST);   // alone in its request, so the part-URL rules let it through
        String e2 = upload(upload, 2, FIRST);
        complete(upload, part(1, e1, LAST), part(2, e2, FIRST)).then().statusCode(400)
                .body("error.code", equalTo("PARTS_MISMATCH")).body("error.details.part", equalTo(1));
    }

    @Test
    void ac4_theSweeperWins() throws Exception {
        Started upload = started();
        String e1 = upload(upload, 1, FIRST);
        String e2 = upload(upload, 2, LAST);
        // The sweeper's conditional update came first (VID-06); its row delete is still to come.
        sql.update("UPDATE videos SET status = 'UPLOAD_ENDED', version = version + 1 WHERE id = ?", upload.videoId());
        refused(complete(upload, part(1, e1, FIRST), part(2, e2, LAST)), 410, "UPLOAD_ENDED");
        assertThat(jobs(upload.videoId())).isZero();
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id = ?", Long.class,
                upload.videoId())).isZero();
    }

    @Test
    void d135_s3CompletedButTheTransactionFailed() throws Exception {
        Started upload = started();
        String e1 = upload(upload, 1, FIRST);
        String e2 = upload(upload, 2, LAST);
        String s3UploadId = sql.queryForObject("SELECT s3_upload_id FROM uploads WHERE id = ?", String.class,
                upload.uploadId());
        s3.completeMultipartUpload(r -> r.bucket(TestAws.RAW_BUCKET).key(RawStorage.sourceKey(upload.videoId()))
                .uploadId(s3UploadId).multipartUpload(m -> m.parts(
                        CompletedPart.builder().partNumber(1).eTag(e1).build(),
                        CompletedPart.builder().partNumber(2).eTag(e2).build())));

        complete(upload, part(1, e1, FIRST), part(2, e2, LAST)).then().statusCode(202);
        assertThat(status(upload.videoId())).isEqualTo("PREPARING");
        assertThat(jobs(upload.videoId())).isEqualTo(1);
    }

    @Test
    void aCompleteCommittedButTheCredentialWasNotMarked() {
        Started upload = started();
        sql.update("DELETE FROM uploads WHERE id = ?", upload.uploadId());
        sql.update("UPDATE videos SET status = 'PREPARING', version = version + 1 WHERE id = ?", upload.videoId());
        complete(upload, part(1, "e", 1)).then().statusCode(202).body("status", equalTo("PREPARING"));
        assertThat(redis.opsForHash().get(UploadCredentials.key(upload.hash()), "ended")).isEqualTo("COMPLETED");
        assertThat(redis.getExpire(UploadCredentials.key(upload.hash()))).isBetween(590L, 600L);
    }

    @Test
    void refusals() {
        Started upload = started();
        refused(complete(upload, "x".repeat(43), Map.of("parts", List.of(part(1, "e", 1)))), 401,
                "UPLOAD_CREDENTIAL_INVALID");
        refused(complete(upload, upload.credential(), null), 400, "FIELD_INVALID");
        refused(complete(upload, upload.credential(), Map.of("parts", List.of())), 400, "FIELD_INVALID");
        refused(complete(upload, upload.credential(), Map.of("parts", List.of(Map.of("partNumber", 1,
                "sizeBytes", 5)))), 400, "FIELD_INVALID");

        sql.update("UPDATE uploads SET pause_kind = 'MANUAL', paused_at = now(), version = version + 1 WHERE id = ?",
                upload.uploadId());
        refused(complete(upload, part(1, "e", 1)), 409, "UPLOAD_NOT_ACTIVE");

        Started cancelled = started();
        credentials.end(cancelled.hash(), EndState.CANCELLED);
        refused(complete(cancelled, part(1, "e", 1)), 410, "UPLOAD_ENDED");
        assertThat(Duration.ofSeconds(redis.getExpire(UploadCredentials.key(cancelled.hash())))).isPositive();
    }
}
