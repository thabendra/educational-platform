package com.sparta.video.upload;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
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
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.platform.testing.ErrorSchema;
import com.sparta.video.TestAccount;
import com.sparta.video.TestAws;
import com.sparta.video.TestRedis;

import io.micrometer.core.instrument.MeterRegistry;
import io.restassured.response.Response;

import software.amazon.awssdk.services.s3.S3Client;

/**
 * The whole Video on PostgreSQL, LocalStack (S3, SQS) and Redis, for the upload API tests: one Spring context for all
 * of them, its containers (started once) and helpers. Each test uses its own vendor, so they don't see each other's rows.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true", // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + UploadApiSupport.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Import(TestAccount.class)
@ExtendWith(OutputCaptureExtension.class)
abstract class UploadApiSupport {

    static final String SERVER = "video-upload-test";

    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    static LocalStackContainer aws = TestAws.create();

    static GenericContainer<?> redisContainer = TestRedis.create();

    static {   // started once for every class of the shared context; Ryuk removes them at the end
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

    @Autowired
    UploadCredentials credentials;

    CapturedOutput output;

    @org.junit.jupiter.api.BeforeEach
    void output(CapturedOutput captured) {
        output = captured;
    }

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
}
