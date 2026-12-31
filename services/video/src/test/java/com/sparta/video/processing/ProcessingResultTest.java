package com.sparta.video.processing;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.contracts.test.EventContract;
import com.sparta.video.TestAccount;
import com.sparta.video.TestAws;
import com.sparta.video.TestRedis;
import com.sparta.video.upload.RawStorage;

import io.micrometer.core.instrument.MeterRegistry;
import io.restassured.path.json.JsonPath;

import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;

/**
 * processing.result on sparta-results, on the whole Video with LocalStack (VID-07, AC-1 to AC-5): the Worker's answer
 * as it sends it, the video's row, its files in both buckets, and the events as they reach Video's topic (checked
 * against the contract).
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=video-processing-test",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Import(TestAccount.class)
@ExtendWith(OutputCaptureExtension.class)
class ProcessingResultTest {

    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    static LocalStackContainer aws = TestAws.create();

    static GenericContainer<?> redisContainer = TestRedis.create();

    static {
        db.start();
        aws.start();
        redisContainer.start();
    }

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        TestAws.settings(registry, aws);
        TestRedis.settings(registry, redisContainer);
    }

    static S3Client s3;
    static SqsClient sqs;

    @BeforeAll
    static void clients() {
        s3 = TestAws.s3(aws);
        sqs = TestAws.sqs(aws);
    }

    @AfterAll
    static void close() {
        s3.close();
        sqs.close();
    }

    @Autowired
    JdbcTemplate sql;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    MeterRegistry meters;

    /** A video waiting for its result: its vendor (channel "Kim Films", name version 3), its job, its files. */
    record Waiting(UUID videoId, UUID vendorId, UUID jobId, String title) {
    }

    Waiting waiting(String status) {
        UUID vendor = UUID.randomUUID();
        UUID video = UUID.randomUUID();
        UUID job = UUID.randomUUID();
        sql.update("INSERT INTO vendor_copy (vendor_id, channel_name, name_version, status, status_version,"
                + " rights_accepted, rights_version) VALUES (?, 'Kim Films', 3, 'ACTIVE', 1, true, 1)", vendor);
        sql.update("INSERT INTO videos (id, vendor_id, status, title, description, title_key, description_key,"
                + " file_size, width, height) VALUES (?, ?, ?, ?, 'About it', ?, ?, 10, 1920, 1080)", video, vendor,
                status, "Title " + video, "t" + video, "d" + video);
        sql.update("INSERT INTO processing_jobs (id, video_id, attempt, status) VALUES (?, ?, 1, 'QUEUED')", job,
                video);
        put(TestAws.RAW_BUCKET, RawStorage.sourceKey(video));
        put(TestAws.RAW_BUCKET, RawStorage.thumbnailKey(video, "png"));
        put(TestAws.MEDIA_BUCKET, MediaFiles.streamsPrefix(video) + "master.m3u8");
        put(TestAws.MEDIA_BUCKET, MediaFiles.streamsPrefix(video) + "720p/seg-1.m4s");
        put(TestAws.MEDIA_BUCKET, MediaFiles.thumbnailsPrefix(video) + "1.jpg");
        return new Waiting(video, vendor, job, "Title " + video);
    }

    static void put(String bucket, String key) {
        s3.putObject(r -> r.bucket(bucket).key(key), RequestBody.fromBytes(new byte[4]));
    }

    static int files(String bucket, String prefix) {
        return s3.listObjectsV2(r -> r.bucket(bucket).prefix(prefix)).contents().size();
    }

    static Map<String, Object> result(Waiting video, String outcome, String reason) {
        Map<String, Object> result = new HashMap<>();
        result.put("jobId", video.jobId().toString());
        result.put("videoId", video.videoId().toString());
        result.put("attempt", 1);
        result.put("outcome", outcome);
        result.put("reason", reason);
        result.put("qualities", List.of());
        if ("DONE".equals(outcome)) {
            result.put("durationSec", 3540);
            result.put("width", 1920);
            result.put("height", 1080);
            result.put("qualities", List.of(1080, 720, 480, 360, 240));
            result.put("hlsManifestKey", "streams/" + video.videoId() + "/master.m3u8");
            result.put("dashManifestKey", "streams/" + video.videoId() + "/manifest.mpd");
            result.put("thumbnailKey", "thumbnails/" + video.videoId() + "/1.jpg");
        }
        return result;
    }

    /** As the Worker sends it: the plain result, type and eventId attributes (WRK-06). */
    static void send(Map<String, Object> result) {
        String json = writeJson(result);
        EventContract.assertValid("processing.result", json);
        String url = sqs.getQueueUrl(q -> q.queueName(TestAws.RESULTS)).queueUrl();
        sqs.sendMessage(m -> m.queueUrl(url).messageBody(json).messageAttributes(Map.of(
                "type", MessageAttributeValue.builder().dataType("String").stringValue("processing.result").build(),
                "eventId", MessageAttributeValue.builder().dataType("String")
                        .stringValue(UUID.randomUUID().toString()).build())));
    }

    static String writeJson(Object value) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    static void waitFor(BooleanSupplier condition) {
        Instant until = Instant.now().plusSeconds(20);
        while (!condition.getAsBoolean()) {
            assertThat(Instant.now()).as("waited 20 s").isBefore(until);
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }

    String status(Waiting video) {
        return sql.queryForObject("SELECT status FROM videos WHERE id = ?", String.class, video.videoId());
    }

    long outbox(Waiting video) {
        return sql.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id = ?", Long.class, video.videoId());
    }

    double results(String outcome) {
        return meters.counter("video.processing.results", "outcome", outcome).count();
    }

    /** The events that reached Video's topic for this video, each checked against the contract. */
    static List<JsonPath> events(Waiting video, String type) {
        List<JsonPath> found = new ArrayList<>();
        String url = sqs.getQueueUrl(q -> q.queueName(TestAws.VIDEO_EVENTS_READER)).queueUrl();
        Instant until = Instant.now().plusSeconds(20);
        while (found.isEmpty() && Instant.now().isBefore(until)) {
            for (Message m : sqs.receiveMessage(r -> r.queueUrl(url).maxNumberOfMessages(10).waitTimeSeconds(1)
                    .visibilityTimeout(0)).messages()) {
                if (m.body().contains(video.videoId().toString())) {
                    EventContract.assertValid(type, m.body());
                    found.add(JsonPath.from(m.body()));
                    sqs.deleteMessage(d -> d.queueUrl(url).receiptHandle(m.receiptHandle()));
                }
            }
        }
        return found;
    }

    // ── AC-6: VideoSyncService/ListVideosForSync ─────────────────────────────────────────────────────────────

    static final List<String> STATUSES = List.of("UPLOADING", "PREPARING", "AVAILABLE", "REJECTED", "DELETING",
            "DELETE_FAILED", "DELETED", "UPLOAD_ENDED");

    @Test
    void ac6_theSyncPagesHoldOnlyAvailableAndDeleted_inIdOrder() {
        UUID vendor = UUID.randomUUID();
        sql.update("INSERT INTO vendor_copy (vendor_id, channel_name, name_version, status, status_version,"
                + " rights_accepted, rights_version) VALUES (?, 'Sync Films', 4, 'ACTIVE', 1, true, 1)", vendor);
        Map<UUID, String> mine = new HashMap<>();
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < 1234; i++) {
            UUID id = UUID.randomUUID();
            String status = STATUSES.get(i % STATUSES.size());
            mine.put(id, status);
            rows.add(new Object[] {id, vendor, status, "Sync " + i, "s" + id, "d" + id,
                "AVAILABLE".equals(status) ? "thumbnails/" + id + "/1.jpg" : null});
        }
        sql.batchUpdate("INSERT INTO videos (id, vendor_id, status, title, description, title_key, description_key,"
                + " file_size, width, height, thumbnail_key, published_at) VALUES (?, ?, ?, ?, 'd', ?, ?, 1, 1280, 720,"
                + " ?, CASE WHEN ?::text IS NULL THEN NULL ELSE now() END)", rows.stream()
                .map(r -> new Object[] {r[0], r[1], r[2], r[3], r[4], r[5], r[6], r[6]}).toList());

        io.grpc.ManagedChannel channel = io.grpc.inprocess.InProcessChannelBuilder.forName("video-processing-test")
                .build();
        try {
            var sync = com.sparta.contracts.video.v1.VideoSyncServiceGrpc.newBlockingStub(channel);
            List<com.sparta.contracts.video.v1.VideoSyncItem> seen = new ArrayList<>();
            String after = "";
            int pages = 0;
            do {
                var page = sync.listVideosForSync(com.sparta.contracts.common.v1.SyncPageRequest.newBuilder()
                        .setAfterId(after).setPageSize(100).build());
                assertThat(page.getItemsCount()).isLessThanOrEqualTo(100);
                seen.addAll(page.getItemsList());
                after = page.getNextAfterId();
                pages++;
            } while (!after.isEmpty());
            assertThat(pages).as("309 of mine (2 of the 8 statuses) and others' rows, 100 a page")
                    .isGreaterThanOrEqualTo(4);

            List<String> ids = seen.stream().map(com.sparta.contracts.video.v1.VideoSyncItem::getVideoId).toList();
            assertThat(ids).as("ids ascending, as PostgreSQL orders uuid")
                    .isSortedAccordingTo(java.util.Comparator.naturalOrder()).doesNotHaveDuplicates();   // byte order
            var ofMine = seen.stream().filter(item -> mine.containsKey(UUID.fromString(item.getVideoId()))).toList();
            long expected = mine.values().stream().filter(st -> st.equals("AVAILABLE") || st.equals("DELETED"))
                    .count();
            assertThat(ofMine).hasSize((int) expected);
            assertThat(ofMine).allSatisfy(item -> {
                assertThat(item.getStatus().name()).isEqualTo(mine.get(UUID.fromString(item.getVideoId())));
                assertThat(item.getVendorId()).isEqualTo(vendor.toString());
                assertThat(item.getChannelName()).isEqualTo("Sync Films");
                assertThat(item.getChannelNameVersion()).isEqualTo(4);
            });
            var available = ofMine.stream().filter(item -> item.getStatus().name().equals("AVAILABLE")).findFirst()
                    .orElseThrow();
            assertThat(available.getThumbKey()).startsWith("thumbnails/");
            assertThat(available.hasPublishedAt()).isTrue();
            var deleted = ofMine.stream().filter(item -> item.getStatus().name().equals("DELETED")).findFirst()
                    .orElseThrow();
            assertThat(deleted.getThumbKey()).isEmpty();
            assertThat(deleted.hasPublishedAt()).isFalse();

            var whole = sync.listVideosForSync(com.sparta.contracts.common.v1.SyncPageRequest.getDefaultInstance());
            assertThat(whole.getItemsCount()).as("unset: 500").isLessThanOrEqualTo(500);
            assertThat(org.assertj.core.api.Assertions.catchThrowableOfType(io.grpc.StatusRuntimeException.class,
                    () -> sync.listVideosForSync(com.sparta.contracts.common.v1.SyncPageRequest.newBuilder()
                            .setAfterId("nope").build())).getStatus().getCode())
                    .isEqualTo(io.grpc.Status.Code.INVALID_ARGUMENT);
        } finally {
            channel.shutdownNow();
        }
        assertThat(VideoSyncGrpcService.pageSize(0)).isEqualTo(500);
        assertThat(VideoSyncGrpcService.pageSize(-3)).isEqualTo(500);
        assertThat(VideoSyncGrpcService.pageSize(5000)).isEqualTo(1000);
        assertThat(VideoSyncGrpcService.pageSize(7)).isEqualTo(7);
    }

    // ── VID-08: VideoService/ListMyVideos through the real gRPC server (the caller from the headers) ──────────

    @Test
    void theVendorListAnswersOnlyAVendor_fromTheHeaders() {
        Waiting video = waiting("AVAILABLE");
        io.grpc.ManagedChannel channel = io.grpc.inprocess.InProcessChannelBuilder.forName("video-processing-test")
                .build();
        try {
            var asVendor = com.sparta.contracts.video.v1.VideoServiceGrpc.newBlockingStub(channel)
                    .withInterceptors(io.grpc.stub.MetadataUtils.newAttachHeadersInterceptor(headers(video.vendorId(),
                            "VENDOR")));
            var page = asVendor.listMyVideos(com.sparta.contracts.video.v1.MyVideosRequest.getDefaultInstance());
            assertThat(page.getItemsList()).extracting(com.sparta.contracts.video.v1.MyVideo::getId)
                    .containsExactly(video.videoId().toString());
            assertThat(page.getPageInfo().getPageSize()).isEqualTo(20);

            var asCustomer = com.sparta.contracts.video.v1.VideoServiceGrpc.newBlockingStub(channel)
                    .withInterceptors(io.grpc.stub.MetadataUtils.newAttachHeadersInterceptor(headers(video.vendorId(),
                            "CUSTOMER")));
            assertThat(org.assertj.core.api.Assertions.catchThrowableOfType(io.grpc.StatusRuntimeException.class,
                    () -> asCustomer.listMyVideos(com.sparta.contracts.video.v1.MyVideosRequest.getDefaultInstance()))
                    .getStatus().getCode()).isEqualTo(io.grpc.Status.Code.PERMISSION_DENIED);
        } finally {
            channel.shutdownNow();
        }
    }

    static io.grpc.Metadata headers(UUID user, String role) {
        io.grpc.Metadata headers = new io.grpc.Metadata();
        headers.put(com.sparta.platform.core.grpc.CallerContext.USER_ID, user.toString());
        headers.put(com.sparta.platform.core.grpc.CallerContext.USER_ROLE, role);
        return headers;
    }

    @Test
    void ac1_ac2_doneTwice_publishesOnce() {
        Waiting video = waiting("PREPARING");
        redis.opsForValue().set(ProcessingResultListener.FEED_LATEST, "cached page");
        double before = results("done");

        send(result(video, "DONE", null));
        waitFor(() -> "AVAILABLE".equals(status(video)));
        Map<String, Object> row = sql.queryForMap("SELECT published_at, array_to_string(ladder, ',') AS ladder,"
                + " duration_s, thumbnail_key FROM videos WHERE id = ?", video.videoId());
        assertThat(((java.sql.Timestamp) row.get("published_at")).toInstant()).isAfter(Instant.now().minusSeconds(60));
        assertThat(row).containsEntry("ladder", "1080p,720p,480p,360p,240p").containsEntry("duration_s", 3540)
                .containsEntry("thumbnail_key", "thumbnails/" + video.videoId() + "/1.jpg");
        assertThat(sql.queryForObject("SELECT status FROM processing_jobs WHERE id = ?", String.class, video.jobId()))
                .isEqualTo("DONE");
        waitFor(() -> !Boolean.TRUE.equals(redis.hasKey(ProcessingResultListener.FEED_LATEST)));

        List<JsonPath> published = events(video, "video.published");
        assertThat(published).hasSize(1);
        JsonPath event = published.get(0);
        assertThat(event.getString("type")).isEqualTo("video.published");
        assertThat(event.getString("payload.channelName")).isEqualTo("Kim Films");
        assertThat(event.getLong("payload.channelNameVersion")).isEqualTo(3);
        assertThat(event.getString("payload.title")).isEqualTo(video.title());
        assertThat(event.getString("payload.description")).isEqualTo("About it");
        assertThat(event.getLong("payload.durationSec")).isEqualTo(3540);

        send(result(video, "DONE", null));   // AC-2: delivered again
        waitFor(() -> results("done") - before >= 2);
        assertThat(outbox(video)).as("one video.published").isEqualTo(1);
        assertThat(files(TestAws.MEDIA_BUCKET, "streams/" + video.videoId())).as("the streams stay").isEqualTo(2);
    }

    @Test
    void ac3_rejectedNotLandscape() {
        Waiting video = waiting("PREPARING");
        send(result(video, "REJECTED", "NOT_LANDSCAPE"));
        waitFor(() -> "REJECTED".equals(status(video)));

        assertThat(sql.queryForObject("SELECT rejected_reason FROM videos WHERE id = ?", String.class,
                video.videoId())).isEqualTo(RejectReasons.text(
                        com.sparta.contracts.events.ProcessingResult.Reason.NOT_LANDSCAPE));
        assertThat(sql.queryForMap("SELECT status, error FROM processing_jobs WHERE id = ?", video.jobId()))
                .containsEntry("status", "FAILED").containsEntry("error", "NOT_LANDSCAPE");
        List<JsonPath> rejected = events(video, "video.rejected");
        assertThat(rejected).hasSize(1);
        assertThat(rejected.get(0).getString("payload.reason")).startsWith("The video must be wider than it is tall.");
        waitFor(() -> files(TestAws.MEDIA_BUCKET, "streams/" + video.videoId()) == 0   // streams/, then thumbnails/
                && files(TestAws.MEDIA_BUCKET, "thumbnails/" + video.videoId()) == 0);
        assertThat(files(TestAws.RAW_BUCKET, "raw/" + video.videoId())).as("the raw file is kept").isEqualTo(2);
    }

    @Test
    void ac4_failed_allFilesGo_andTheRowIsATombstone() {
        Waiting video = waiting("PREPARING");
        double before = results("failed");
        send(result(video, "FAILED", "INTERNAL"));
        waitFor(() -> "DELETED".equals(status(video)));

        assertThat(files(TestAws.RAW_BUCKET, "raw/" + video.videoId())).isZero();
        assertThat(files(TestAws.MEDIA_BUCKET, "streams/" + video.videoId())).isZero();
        assertThat(files(TestAws.MEDIA_BUCKET, "thumbnails/" + video.videoId())).isZero();
        assertThat(sql.queryForObject("SELECT rejected_reason FROM videos WHERE id = ?", String.class,
                video.videoId())).isEqualTo(RejectReasons.FAILED);
        List<JsonPath> rejected = events(video, "video.rejected");
        assertThat(rejected).hasSize(1);
        assertThat(rejected.get(0).getString("payload.reason")).isEqualTo(RejectReasons.FAILED);
        assertThat(results("failed") - before).isEqualTo(1);
    }

    @Test
    void aRejectWithACodeNobodyKnowsIsTreatedLikeFailed() {
        Waiting video = waiting("PREPARING");
        send(result(video, "REJECTED", "INTERNAL"));
        waitFor(() -> "DELETED".equals(status(video)));
        assertThat(events(video, "video.rejected").get(0).getString("payload.reason")).isEqualTo(RejectReasons.FAILED);
    }

    @Test
    void ac5_aLateDoneForAVideoBeingDeleted(CapturedOutput output) {
        Waiting video = waiting("DELETING");
        send(result(video, "DONE", null));
        waitFor(() -> files(TestAws.MEDIA_BUCKET, "streams/" + video.videoId()) == 0   // streams/, then thumbnails/
                && files(TestAws.MEDIA_BUCKET, "thumbnails/" + video.videoId()) == 0);

        assertThat(status(video)).isEqualTo("DELETING");
        assertThat(outbox(video)).as("no event").isZero();
        waitFor(() -> output.getAll().contains("processing.late_result"));
        Waiting gone = waiting("DELETED");
        send(result(gone, "DONE", null));
        waitFor(() -> files(TestAws.MEDIA_BUCKET, "streams/" + gone.videoId()) == 0);
        assertThat(status(gone)).isEqualTo("DELETED");
    }
}
