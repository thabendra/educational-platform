package com.sparta.video.upload;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.sparta.video.TestAws;
import com.sparta.video.vendor.VendorSignals;

import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;

import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;

/** The job video.upload-sweeper on the whole Video, with back-dated rows (VID-06, AC-1 to AC-5). */
class UploadSweeperTest extends UploadApiSupport {

    static final int PART = 5 * 1024 * 1024;

    @Autowired
    UploadSweeper sweeper;

    @Autowired
    ApplicationEventPublisher events;

    @Autowired
    PlatformTransactionManager transactions;

    @Autowired
    UploadStore uploadStore;

    record Started(UUID vendorId, UUID uploadId, UUID videoId, String credential, String title, String s3UploadId) {

        String key() {
            return UploadCredentials.key(UploadCredentials.hash(credential));
        }
    }

    /** A started upload with one part and its thumbnail in S3, as the browser leaves them. */
    Started started() throws Exception {
        UUID vendor = vendor("ACTIVE", true);
        String title = "Sweep " + UUID.randomUUID();
        Map<String, Object> body = new HashMap<>(form(title, "sweep " + UUID.randomUUID()));
        body.put("file", Map.of("fileName", "a.mp4", "contentType", "video/mp4", "sizeBytes", PART + 1000, "width",
                1280, "height", 720));
        Response reply = start(vendor, body);
        reply.then().statusCode(201);
        UUID uploadId = UUID.fromString(reply.path("uploadId"));
        UUID videoId = UUID.fromString(reply.path("videoId"));
        String credential = reply.path("uploadCredential");
        s3.putObject(r -> r.bucket(TestAws.RAW_BUCKET).key(RawStorage.thumbnailKey(videoId, "jpg")),
                RequestBody.fromBytes(new byte[10]));
        List<Map<String, Object>> urls = partUrls(uploadId, credential).then().statusCode(200).extract().path("urls");
        HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create((String) urls.get(0).get("url")))
                .PUT(HttpRequest.BodyPublishers.ofByteArray(new byte[PART])).build(),
                HttpResponse.BodyHandlers.discarding());
        String s3UploadId = sql.queryForObject("SELECT s3_upload_id FROM uploads WHERE id = ?", String.class, uploadId);
        return new Started(vendor, uploadId, videoId, credential, title, s3UploadId);
    }

    Response partUrls(UUID uploadId, String credential) {
        return given().port(port).contentType("application/json").header("X-Upload-Token", credential)
                .body(Map.of("parts", List.of(Map.of("partNumber", 1, "sizeBytes", PART))))
                .post("/v1/uploads/" + uploadId + "/part-urls");
    }

    void silentFor(Started upload, int minutes) {
        sql.update("UPDATE uploads SET last_activity_at = now() - make_interval(mins => ?), version = version + 1"
                + " WHERE id = ?", minutes, upload.uploadId());
    }

    void pausedFor(Started upload, int minutes) {
        sql.update("UPDATE uploads SET pause_kind = 'MANUAL', paused_at = now() - make_interval(mins => ?),"
                + " last_activity_at = now() - make_interval(mins => ?), version = version + 1 WHERE id = ?",
                minutes, minutes, upload.uploadId());
    }

    /** One run as the scheduler makes it, never asked to stop; the uploads it ended. */
    long sweep() {
        java.util.concurrent.atomic.AtomicLong rows = new java.util.concurrent.atomic.AtomicLong();
        sweeper.run(new com.sparta.platform.jobs.JobContext() {
            @Override
            public String jobName() {
                return UploadSweeper.NAME;
            }

            @Override
            public boolean shouldStop() {
                return false;
            }

            @Override
            public void reportProgress(long done) {
                rows.addAndGet(done);
            }
        });
        return rows.get();
    }

    double ended(String reason) {
        return meters.counter("video.upload.ended", "reason", reason).count();
    }

    String status(Started upload) {
        return sql.queryForObject("SELECT status FROM videos WHERE id = ?", String.class, upload.videoId());
    }

    boolean rowThere(Started upload) {
        return sql.queryForObject("SELECT count(*) FROM uploads WHERE id = ?", Long.class, upload.uploadId()) == 1;
    }

    boolean thumbnailThere(Started upload) {
        return !s3.listObjectsV2(r -> r.bucket(TestAws.RAW_BUCKET).prefix("raw/" + upload.videoId() + "/thumbnail"))
                .contents().isEmpty();
    }

    List<Map<String, Object>> outbox(Started upload) {
        return sql.queryForList("SELECT type, payload::text AS payload FROM outbox WHERE aggregate_id = ?",
                upload.videoId());
    }

    /** Ended by the sweeper: gone from S3 and the database, the credential ended ENDED. */
    void sweptAway(Started upload) {
        assertThat(status(upload)).isEqualTo("UPLOAD_ENDED");
        assertThat(rowThere(upload)).isFalse();
        assertThat(openUploads()).doesNotContain(upload.s3UploadId());
        assertThat(thumbnailThere(upload)).isFalse();
    }

    void anEvent(Started upload, String rule) {
        List<Map<String, Object>> rows = outbox(upload);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0)).containsEntry("type", "video.upload_auto_deleted");
        JsonPath payload = JsonPath.from((String) rows.get(0).get("payload"));
        assertThat(payload.getString("uploadId")).isEqualTo(upload.uploadId().toString());
        assertThat(payload.getString("vendorId")).isEqualTo(upload.vendorId().toString());
        assertThat(payload.getString("fileName")).isEqualTo(upload.title());
        assertThat(payload.getString("rule")).isEqualTo(rule);
    }

    @Test
    void ac1_aManualPause21MinutesOld() throws Exception {
        Started upload = started();
        pausedFor(upload, 21);
        double before = ended("manual_pause");
        assertThat(sweep()).isPositive();

        sweptAway(upload);
        anEvent(upload, "MANUAL_PAUSE_20_MIN");
        assertThat(redis.opsForHash().get(upload.key(), "ended")).isEqualTo("ENDED");
        refused(partUrls(upload.uploadId(), upload.credential()), 410, "UPLOAD_ENDED");   // the browser comes back
        given().port(port).header("X-Upload-Token", upload.credential()).get("/v1/uploads/" + upload.uploadId())
                .then().statusCode(200).body("status", equalTo("ENDED"));
        assertThat(ended("manual_pause") - before).isEqualTo(1);
        assertThat(output.getAll()).contains("upload.swept").doesNotContain(upload.credential());
        assertThat(received(upload.uploadId().toString())).as("Notification gets it").hasSize(1);
    }

    @Test
    void ac2_ac3_elevenMinutesSilent_andTwoMinutes() throws Exception {
        Started silent = started();
        Started alive = started();
        Started pausedShort = started();
        silentFor(silent, 11);
        silentFor(alive, 2);
        pausedFor(pausedShort, 15);   // its own 20 minutes count, not the 10 of silence
        double before = ended("network");
        sweep();

        sweptAway(silent);
        anEvent(silent, "NETWORK_10_MIN");
        assertThat(ended("network") - before).isEqualTo(1);
        for (Started untouched : List.of(alive, pausedShort)) {
            assertThat(status(untouched)).isEqualTo("UPLOADING");
            assertThat(rowThere(untouched)).isTrue();
            assertThat(thumbnailThere(untouched)).isTrue();
            assertThat(outbox(untouched)).isEmpty();
        }
    }

    @Test
    void ac4_aVendorSuspendedDuringTheUpload() throws Exception {
        Started upload = started();
        new TransactionTemplate(transactions).executeWithoutResult(
                status -> events.publishEvent(new VendorSignals.Suspended(upload.vendorId())));
        double before = ended("vendor_suspended");
        sweep();

        sweptAway(upload);
        assertThat(outbox(upload)).as("no notice: the vendor can't log in").isEmpty();
        assertThat(redis.hasKey(upload.key())).isFalse();
        refused(partUrls(upload.uploadId(), upload.credential()), 401, "UPLOAD_CREDENTIAL_INVALID");
        assertThat(ended("vendor_suspended") - before).isEqualTo(1);
    }

    @Test
    void ac5_twoRunsAtOnceEndEachUploadOnce() throws Exception {
        List<Started> uploads = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Started upload = started();
            silentFor(upload, 30);
            uploads.add(upload);
        }
        CompletableFuture.allOf(CompletableFuture.runAsync(this::sweep), CompletableFuture.runAsync(this::sweep))
                .join();
        for (Started upload : uploads) {
            sweptAway(upload);
            assertThat(outbox(upload)).hasSize(1);
        }
        assertThat(sweeper.name()).isEqualTo("video.upload-sweeper");
        assertThat(sweeper.cron()).as("every 60 s, at :00").isEqualTo("0 * * * * *");
    }

    @Test
    void aResumeThatCameFirstWins() throws Exception {
        Started upload = started();
        silentFor(upload, 11);
        UploadStore.Sweepable picked = new UploadStore.Sweepable(uploadStore.upload(upload.uploadId()).orElseThrow(),
                UploadStore.SweepRule.NETWORK);   // what the sweeper read
        given().port(port).header("X-Upload-Token", upload.credential())
                .post("/v1/uploads/" + upload.uploadId() + "/resume").then().statusCode(200);   // just after the pick

        assertThat(sweeper.sweep(picked)).isFalse();
        assertThat(status(upload)).isEqualTo("UPLOADING");
        assertThat(rowThere(upload)).isTrue();
        assertThat(outbox(upload)).isEmpty();
        partUrls(upload.uploadId(), upload.credential()).then().statusCode(200);
    }

    /** The messages on the test queue subscribed to Video's topic that mention this text (up to 20 s). */
    static List<String> received(String text) {
        List<String> found = new ArrayList<>();
        try (SqsClient sqs = TestAws.sqs(aws)) {
            String url = sqs.getQueueUrl(q -> q.queueName(TestAws.VIDEO_EVENTS_READER)).queueUrl();
            long until = System.currentTimeMillis() + 20_000;
            while (found.isEmpty() && System.currentTimeMillis() < until) {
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
}
