package com.sparta.video.upload;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.contracts.video.v1.HasActiveUploadResponse;
import com.sparta.contracts.video.v1.VideoLookupServiceGrpc;
import com.sparta.platform.testing.ErrorSchema;
import com.sparta.video.TestAccount;
import com.sparta.video.TestAws;
import com.sparta.video.TestRedis;

import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.micrometer.core.instrument.MeterRegistry;
import io.restassured.response.Response;

import software.amazon.awssdk.services.s3.S3Client;

/** POST /v1/uploads on the whole Video: PostgreSQL, LocalStack S3, Redis (VID-02, AC-1 to AC-8). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true", // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + UploadApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@Import(TestAccount.class)
@ExtendWith(OutputCaptureExtension.class)
class UploadApiTest {

    static final String SERVER = "video-upload-test";

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @Container
    static LocalStackContainer aws = TestAws.create();

    @Container
    static GenericContainer<?> redisContainer = TestRedis.create();

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        TestAws.settings(registry, aws);
        TestRedis.settings(registry, redisContainer);
    }

    static S3Client s3;

    @BeforeAll
    static void s3() {
        s3 = TestAws.s3(aws);
    }

    @AfterAll
    static void close() {
        s3.close();
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate sql;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    MeterRegistry meters;

    @Autowired
    UploadGauge gauge;

    static Map<String, Object> form(String title, String description) {
        return Map.of("title", title, "description", description,
                "file", Map.of("fileName", "intro.mp4", "contentType", "video/mp4", "sizeBytes", 734_003_200L,
                        "width", 1280, "height", 720, "durationSec", 3540),
                "thumbnail", Map.of("contentType", "image/jpeg", "sizeBytes", 182_340));
    }

    UUID vendor(String status, boolean rights) {
        UUID id = UUID.randomUUID();
        sql.update("INSERT INTO vendor_copy (vendor_id, channel_name, name_version, status, status_version,"
                + " rights_accepted, rights_version) VALUES (?, 'Channel', 1, ?, 1, ?, 1)", id, status, rights);
        return id;
    }

    Response start(UUID vendor, String role, String key, Object body) {
        var request = given().port(port).contentType("application/json").header("X-User-Id", vendor.toString())
                .header("X-Role", role).header("Idempotency-Key", key);
        return (body == null ? request : request.body(body)).post("/v1/uploads");
    }

    Response start(UUID vendor, Object body) {
        return start(vendor, "VENDOR", UUID.randomUUID().toString(), body);
    }

    void refused(Response reply, int status, String code) {
        reply.then().statusCode(status).body("error.code", equalTo(code));
        ErrorSchema.assertValid(reply.asString());
    }

    long count(String table, UUID vendor) {
        return sql.queryForObject("SELECT count(*) FROM " + table + " WHERE vendor_id = ?", Long.class, vendor);
    }

    List<String> openUploads() {
        return s3.listMultipartUploads(r -> r.bucket(TestAws.RAW_BUCKET)).uploads().stream()
                .map(u -> u.uploadId()).toList();
    }

    @Test
    void ac1_aValidFormStartsTheUpload(CapturedOutput output) {
        UUID vendor = vendor("ACTIVE", true);
        Response reply = start(vendor, form("Intro to Java", "The first lesson of the Java course."));
        reply.then().statusCode(201).body("uploadCredentialIdleTtlSec", equalTo(900))
                .body("minPartBytes", equalTo(5_242_880)).body("maxPartBytes", equalTo(52_428_800))
                .body("maxParts", equalTo(10_000)).body("thumbnailUpload.method", equalTo("PUT"))
                .body("thumbnailUpload.headers.Content-Type", equalTo("image/jpeg"))
                .body("thumbnailUpload.expiresInSec", equalTo(900));
        UUID videoId = UUID.fromString(reply.path("videoId"));
        UUID uploadId = UUID.fromString(reply.path("uploadId"));
        String credential = reply.path("uploadCredential");
        assertThat(videoId.version()).isEqualTo(7);
        assertThat((String) reply.path("thumbnailUpload.url")).contains("/raw/" + videoId + "/thumbnail.jpg");

        Map<String, Object> video = sql.queryForMap("SELECT * FROM videos WHERE id = ?", videoId);
        assertThat(video).containsEntry("status", "UPLOADING").containsEntry("vendor_id", vendor)
                .containsEntry("title", "Intro to Java").containsEntry("title_key", "introtojava")
                .containsEntry("file_size", 734_003_200L).containsEntry("width", 1280).containsEntry("height", 720)
                .containsEntry("duration_s", 3540);
        Map<String, Object> upload = sql.queryForMap("SELECT * FROM uploads WHERE id = ?", uploadId);
        assertThat(upload).containsEntry("video_id", videoId).containsEntry("vendor_id", vendor)
                .containsEntry("credential_hash", UploadCredentials.hash(credential));
        assertThat(openUploads()).contains((String) upload.get("s3_upload_id"));
        assertThat(redis.opsForHash().get(UploadCredentials.key(UploadCredentials.hash(credential)), "uploadId"))
                .isEqualTo(uploadId.toString());

        // Security: the credential and the presigned URL are never logged; upload.started is.
        assertThat(output.getAll()).contains("upload.started").doesNotContain(credential)
                .doesNotContain((String) reply.path("thumbnailUpload.url"));
        assertThat(meters.counter("video.upload.started", "result", "started").count()).isPositive();
    }

    @Test
    void ac2_ac3_theFileRules() {
        UUID vendor = vendor("ACTIVE", true);
        Map<String, Object> vertical = new java.util.HashMap<>(form("t", "d"));
        vertical.put("file", Map.of("fileName", "a.mp4", "contentType", "video/mp4", "sizeBytes", 1, "width", 720,
                "height", 1280));
        refused(start(vendor, vertical), 400, "RESOLUTION_NOT_ALLOWED");
        Map<String, Object> mov = new java.util.HashMap<>(form("t", "d"));
        mov.put("file", Map.of("fileName", "a.mov", "contentType", "video/quicktime", "sizeBytes", 1, "width", 1280,
                "height", 720));
        refused(start(vendor, mov), 400, "FILE_TYPE_NOT_ALLOWED");
        Map<String, Object> big = new java.util.HashMap<>(form("t", "d"));
        big.put("file", Map.of("fileName", "a.mp4", "contentType", "video/mp4", "sizeBytes", 5_368_709_120L,
                "width", 1280, "height", 720));
        refused(start(vendor, big), 400, "FILE_TOO_LARGE");
        Map<String, Object> gif = new java.util.HashMap<>(form("t", "d"));
        gif.put("thumbnail", Map.of("contentType", "image/gif", "sizeBytes", 10));
        refused(start(vendor, gif), 400, "THUMBNAIL_INVALID");
        Map<String, Object> noTitle = new java.util.HashMap<>(form("t", "d"));
        noTitle.remove("title");
        start(vendor, noTitle).then().statusCode(400).body("error.code", equalTo("FIELD_INVALID"))
                .body("error.field", equalTo("title"));
        refused(start(vendor, null), 400, "FIELD_INVALID");
        assertThat(count("videos", vendor)).isZero();
    }

    @Test
    void ac4_aDuplicateTitleIgnoringCapitalsAndSpaces() {
        UUID vendor = vendor("ACTIVE", true);
        UUID existing = UUID.randomUUID();
        sql.update("INSERT INTO videos (id, vendor_id, status, title, description, title_key, description_key,"
                + " file_size, width, height) VALUES (?, ?, 'AVAILABLE', 'Intro to C', 'old', 'introtoc', 'old', 1,"
                + " 1280, 720)", existing, vendor);
        Response reply = start(vendor, form("intro to  c", "new"));
        refused(reply, 409, "DUPLICATE_TITLE");
        reply.then().body("error.details.videoId", equalTo(existing.toString()))
                .body("error.details.title", equalTo("Intro to C"));
        refused(start(vendor, form("Other", "OLD")), 409, "DUPLICATE_DESCRIPTION");
        // CR-09: a rejected video's title is free again.
        sql.update("UPDATE videos SET status = 'REJECTED', version = version + 1 WHERE id = ?", existing);
        start(vendor, form("intro to  c", "new")).then().statusCode(201);
    }

    @Test
    void ac5_oneUploadAtATime_andItsS3UploadIsAborted() {
        UUID vendor = vendor("ACTIVE", true);
        start(vendor, form("First", "first")).then().statusCode(201);
        List<String> before = openUploads();
        refused(start(vendor, form("Second", "second")), 409, "UPLOAD_IN_PROGRESS");
        assertThat(openUploads()).isEqualTo(before);   // refused before S3
        assertThat(count("uploads", vendor)).isEqualTo(1);
    }

    @Test
    void ac5_twoStartsAtOnce_oneWins_andTheLosersS3UploadIsAborted() throws Exception {
        UUID vendor = vendor("ACTIVE", true);
        List<String> before = openUploads();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<Integer>> starts = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                int n = i;
                starts.add(() -> start(vendor, form("Same " + n, "same " + n)).statusCode());
            }
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> f : pool.invokeAll(starts)) {
                statuses.add(f.get());
            }
            assertThat(statuses).containsExactlyInAnyOrder(201, 409, 409, 409);
        } finally {
            pool.shutdown();
        }
        assertThat(count("uploads", vendor)).isEqualTo(1);
        assertThat(count("videos", vendor)).isEqualTo(1);
        List<String> added = new ArrayList<>(openUploads());
        added.removeAll(before);
        assertThat(added).hasSize(1);
    }

    @Test
    void ac6_aVideoStillPreparingDoesntBlock() {
        UUID vendor = vendor("ACTIVE", true);
        sql.update("INSERT INTO videos (id, vendor_id, status, title, description, title_key, description_key,"
                + " file_size, width, height) VALUES (?, ?, 'PREPARING', 'p', 'p', 'p', 'p', 1, 1280, 720)",
                UUID.randomUUID(), vendor);
        start(vendor, form("New", "new")).then().statusCode(201);
    }

    @Test
    void ac7_theVendorMustBeActiveWithRightsAccepted() {
        refused(start(vendor("ACTIVE", false), form("t", "d")), 403, "CONTENT_RIGHTS_NOT_ACCEPTED");
        refused(start(vendor("SUSPENDED", true), form("t", "d")), 403, "FORBIDDEN");
        refused(start(vendor("INVITED", true), form("t", "d")), 403, "FORBIDDEN");
        refused(start(UUID.randomUUID(), form("t", "d")), 403, "FORBIDDEN");   // not copied yet
        refused(start(vendor("ACTIVE", true), "CUSTOMER", UUID.randomUUID().toString(), form("t", "d")), 403,
                "FORBIDDEN");
        refused(given().port(port).contentType("application/json").header("Idempotency-Key",
                UUID.randomUUID().toString()).body(form("t", "d")).post("/v1/uploads"), 401, "UNAUTHENTICATED");
    }

    @Test
    void ac8_theSameKeyTwiceIsOneVideoAndTheSameReply() {
        UUID vendor = vendor("ACTIVE", true);
        String key = UUID.randomUUID().toString();
        String first = start(vendor, "VENDOR", key, form("Once", "once")).then().statusCode(201).extract().asString();
        String again = start(vendor, "VENDOR", key, form("Once", "once")).then().statusCode(201).extract().asString();
        assertThat(again).isEqualTo(first);
        assertThat(count("videos", vendor)).isEqualTo(1);
        refused(start(vendor, "VENDOR", "not-a-uuid", form("x", "x")), 400, "FIELD_INVALID");
    }

    @Test
    void ac5_hasActiveUploadTellsAccount() {
        UUID vendor = vendor("ACTIVE", true);
        ManagedChannel channel = InProcessChannelBuilder.forName(SERVER).build();
        try {
            var lookup = VideoLookupServiceGrpc.newBlockingStub(channel);
            IdRequest asked = IdRequest.newBuilder().setId(vendor.toString()).build();
            assertThat(lookup.hasActiveUpload(asked)).isEqualTo(HasActiveUploadResponse.newBuilder()
                    .setActive(false).build());

            String uploadId = start(vendor, form("Running", "running")).then().statusCode(201).extract()
                    .path("uploadId");
            HasActiveUploadResponse running = lookup.hasActiveUpload(asked);
            assertThat(running.getActive()).isTrue();
            assertThat(running.getUploadId()).isEqualTo(uploadId);

            assertThat(org.assertj.core.api.Assertions.catchThrowableOfType(StatusRuntimeException.class,
                    () -> lookup.hasActiveUpload(IdRequest.newBuilder().setId("nope").build())).getStatus()
                    .getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
        } finally {
            channel.shutdownNow();
        }
    }

    @Test
    void theGaugeCountsTheRunningUploads() {
        start(vendor("ACTIVE", true), form("Counted", "counted")).then().statusCode(201);
        gauge.count();
        long rows = sql.queryForObject("SELECT count(*) FROM uploads", Long.class);
        assertThat(gauge.value()).isEqualTo(rows).isPositive();
        assertThat(meters.get("video.uploads.in_progress").gauge().value()).isEqualTo(rows);
    }

    @Test
    void aLongDescriptionFitsItsKey() {
        UUID vendor = vendor("ACTIVE", true);
        // Random text, so PostgreSQL can't compress the index entry: 5,000 characters of up to 3 bytes each.
        java.util.Random random = new java.util.Random(7);
        StringBuilder text = new StringBuilder();
        while (text.length() < 5_000) {
            text.appendCodePoint(0x4E00 + random.nextInt(20_000));
        }
        start(vendor, form("Long", text.toString())).then().statusCode(201);
    }
}
