package com.sparta.video.watch;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.hamcrest.Matchers.equalTo;

import java.util.List;
import java.util.UUID;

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
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.contracts.video.v1.VideoServiceGrpc;
import com.sparta.contracts.video.v1.WatchVideo;
import com.sparta.platform.core.grpc.CallerContext;
import com.sparta.platform.testing.ErrorSchema;
import com.sparta.video.TestAccount;
import com.sparta.video.TestAws;
import com.sparta.video.TestRedis;
import com.sparta.video.stream.StreamSigner;

import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.stub.MetadataUtils;
import io.micrometer.core.instrument.MeterRegistry;
import io.restassured.response.Response;

/**
 * The watch page's data and the stream access on the whole Video (VID-10, AC-1, AC-3, AC-4, AC-6, AC-7): REST as the
 * gateway calls it (X-User-Id, X-Role), gRPC as GraphQL calls it (x-user-id, x-user-role), Redis for stream_start.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true",
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + WatchApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
        "sparta.video.media.base-url=https://media.sparta.example",
})
@Import(TestAccount.class)
@ExtendWith(OutputCaptureExtension.class)
class WatchApiTest {

    static final String SERVER = "video-watch-test";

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

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate sql;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    MeterRegistry meters;

    UUID vendor() {
        UUID id = UUID.randomUUID();
        sql.update("INSERT INTO vendor_copy (vendor_id, channel_name, name_version, status, status_version,"
                + " rights_accepted, rights_version, subscribers) VALUES (?, 'Kim Films', 1, 'ACTIVE', 1, true, 1, 42)",
                id);
        return id;
    }

    UUID video(UUID vendor, String status) {
        UUID id = UUID.randomUUID();
        boolean available = status.equals("AVAILABLE");
        sql.update("INSERT INTO videos (id, vendor_id, status, title, description, title_key, description_key,"
                + " file_size, width, height, duration_s, view_count, like_count, ladder, thumbnail_key, published_at)"
                + " VALUES (?, ?, ?, 'Intro', 'About it', ?, ?, 1, 1280, 720, 3540, 9, 4, ?::varchar(8)[], ?, "
                + (available ? "now()" : "NULL") + ")", id, vendor, status, "t" + id, "d" + id,
                available ? "{720p,480p,360p,240p}" : null, available ? "thumbnails/" + id + "/1.jpg" : null);
        return id;
    }

    Response access(UUID user, String role, Object videoId) {
        var request = given().port(port);
        if (user != null) {
            request = request.header("X-User-Id", user.toString());
        }
        if (role != null) {
            request = request.header("X-Role", role);
        }
        return request.post("/v1/videos/" + videoId + "/stream-access");
    }

    static void refused(Response reply, int status, String code) {
        reply.then().statusCode(status).body("error.code", equalTo(code));
        ErrorSchema.assertValid(reply.asString());
        assertThat(reply.headers().getValues("Set-Cookie")).as("no cookie when refused").isEmpty();
    }

    double access(String result) {
        return meters.counter(StreamAccessController.METRIC, "result", result).count();
    }

    WatchVideo watch(UUID user, String role, UUID videoId) {
        ManagedChannel channel = InProcessChannelBuilder.forName(SERVER).build();
        try {
            Metadata headers = new Metadata();
            headers.put(CallerContext.USER_ID, user.toString());
            headers.put(CallerContext.USER_ROLE, role);
            return VideoServiceGrpc.newBlockingStub(channel)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
                    .getWatchVideo(IdRequest.newBuilder().setId(videoId.toString()).build());
        } finally {
            channel.shutdownNow();
        }
    }

    Status.Code watchRefused(UUID user, String role, UUID videoId) {
        return catchThrowableOfType(StatusRuntimeException.class, () -> watch(user, role, videoId)).getStatus()
                .getCode();
    }

    @Test
    void ac1_aCustomerGetsTheCookiesAndTheManifests(CapturedOutput output) {
        UUID video = video(vendor(), "AVAILABLE");
        UUID customer = UUID.randomUUID();
        double granted = access("granted");

        Response reply = access(customer, "CUSTOMER", video);
        reply.then().statusCode(200)
                .body("manifests.hls", equalTo("https://media.sparta.example/streams/" + video + "/master.m3u8"))
                .body("manifests.dash", equalTo("https://media.sparta.example/streams/" + video + "/manifest.mpd"))
                .body("expiresInSec", equalTo(60)).body("renewAfterSec", equalTo(40))
                .body("qualities", equalTo(List.of(720, 480, 360, 240)));
        List<String> cookies = reply.headers().getValues("Set-Cookie");
        assertThat(cookies).hasSize(3);
        assertThat(cookies).extracting(c -> c.substring(0, c.indexOf('='))).containsExactly(StreamSigner.POLICY,
                StreamSigner.SIGNATURE, StreamSigner.KEY_PAIR_ID);
        assertThat(cookies).allSatisfy(c -> assertThat(c).contains("; Domain=sparta.example",
                "; Path=/streams/" + video + "/", "; Secure", "; HttpOnly", "; SameSite=Strict", "; Max-Age=60"));
        assertThat(access("granted") - granted).isEqualTo(1);

        String start = redis.opsForValue().get(StreamViewers.startKey(customer, video));
        assertThat(Long.parseLong(start)).isCloseTo(System.currentTimeMillis(), org.assertj.core.data.Offset.offset(
                60_000L));
        assertThat(redis.getExpire(StreamViewers.startKey(customer, video))).as("2 × 3540 s").isBetween(7_000L,
                7_080L);
        assertThat(meters.get(StreamViewers.GAUGE).gauge().value()).isGreaterThanOrEqualTo(1);

        String signature = cookies.get(1).substring(cookies.get(1).indexOf('=') + 1, cookies.get(1).indexOf(';'));
        assertThat(output.getAll()).as("the signature is never logged").doesNotContain(signature);
    }

    @Test
    void ac3_aVideoNotAvailableIsUnavailable_onBothRoads() {
        UUID vendor = vendor();
        UUID customer = UUID.randomUUID();
        double unavailable = access("unavailable");
        for (String status : List.of("PREPARING", "REJECTED", "DELETING", "DELETE_FAILED", "DELETED")) {
            UUID video = video(vendor, status);
            refused(access(customer, "CUSTOMER", video), 410, "VIDEO_UNAVAILABLE");
            refused(access(vendor, "VENDOR", video), 410, "VIDEO_UNAVAILABLE");
            assertThat(watchRefused(customer, "CUSTOMER", video)).as(status).isEqualTo(Status.Code.FAILED_PRECONDITION);
        }
        assertThat(access("unavailable") - unavailable).isEqualTo(10);
        for (String status : List.of("UPLOADING", "UPLOAD_ENDED")) {
            refused(access(customer, "CUSTOMER", video(vendor, status)), 404, "NOT_FOUND");
        }
        refused(access(customer, "CUSTOMER", UUID.randomUUID()), 404, "NOT_FOUND");
        refused(access(customer, "CUSTOMER", "not-a-uuid"), 404, "NOT_FOUND");
    }

    @Test
    void ac4_aVendorWatchesOnlyTheirOwn() {
        UUID a = vendor();
        UUID b = vendor();
        UUID video = video(a, "AVAILABLE");
        UUID preparing = video(a, "PREPARING");
        refused(access(b, "VENDOR", video), 404, "NOT_FOUND");
        refused(access(b, "VENDOR", preparing), 404, "NOT_FOUND");
        assertThat(watchRefused(b, "VENDOR", video)).isEqualTo(Status.Code.NOT_FOUND);
        access(a, "VENDOR", video).then().statusCode(200);
        assertThat(watch(a, "VENDOR", video).getId()).isEqualTo(video.toString());
    }

    @Test
    void theSuperAdminWatchesNothing_andACallWithoutAUserIsRefused() {
        UUID video = video(vendor(), "AVAILABLE");
        UUID admin = UUID.randomUUID();
        refused(access(admin, "SUPER_ADMIN", video), 403, "FORBIDDEN");
        assertThat(watchRefused(admin, "SUPER_ADMIN", video)).isEqualTo(Status.Code.PERMISSION_DENIED);
        refused(access(null, null, video), 401, "UNAUTHENTICATED");
        refused(access(admin, null, video), 401, "UNAUTHENTICATED");
        refused(access(admin, "ROBOT", video), 401, "UNAUTHENTICATED");
        assertThat(watchRefused(admin, "ROBOT", video)).isEqualTo(Status.Code.UNAUTHENTICATED);
    }

    @Test
    void ac6_renewalsEvery40sKeepTheStartAndItsLife() {
        UUID video = video(vendor(), "AVAILABLE");
        UUID customer = UUID.randomUUID();
        access(customer, "CUSTOMER", video).then().statusCode(200);
        String key = StreamViewers.startKey(customer, video);
        String first = redis.opsForValue().get(key);
        for (int renewal = 0; renewal < 15; renewal++) {   // 10 minutes at one every 40 s
            redis.expire(key, java.time.Duration.ofSeconds(100));
            Response reply = access(customer, "CUSTOMER", video);
            reply.then().statusCode(200).body("expiresInSec", equalTo(60)).body("renewAfterSec", equalTo(40));
            assertThat(reply.headers().getValues("Set-Cookie")).hasSize(3);
            assertThat(redis.getExpire(key)).as("the life is set again").isGreaterThan(7_000L);
        }
        assertThat(redis.opsForValue().get(key)).as("the first access time stays").isEqualTo(first);
    }

    @Test
    void ac7_uploadedAtOnlyForTheVideosVendor_andTheWatchData() {
        UUID vendor = vendor();
        UUID video = video(vendor, "AVAILABLE");
        WatchVideo own = watch(vendor, "VENDOR", video);
        assertThat(own.hasUploadedAt()).isTrue();

        WatchVideo seen = watch(UUID.randomUUID(), "CUSTOMER", video);
        assertThat(seen.hasUploadedAt()).isFalse();
        assertThat(seen.getTitle()).isEqualTo("Intro");
        assertThat(seen.getDescription()).isEqualTo("About it");
        assertThat(seen.getChannel().getId()).isEqualTo(vendor.toString());
        assertThat(seen.getChannel().getName()).isEqualTo("Kim Films");
        assertThat(seen.getChannel().getSubscriberCount()).isEqualTo(42);
        assertThat(seen.getDurationSec()).isEqualTo(3540);
        assertThat(seen.getViewCount()).isEqualTo(9);
        assertThat(seen.getLikeCount()).isEqualTo(4);
        assertThat(seen.getQualitiesList()).containsExactly(720, 480, 360, 240);
        assertThat(seen.hasPublishedAt()).isTrue();
        assertThat(seen.hasResumePositionSec()).as("VID-11").isFalse();
        assertThat(seen.getPlayedSec()).isZero();
        assertThat(seen.getThumbnailUrl()).isEqualTo("https://media.sparta.example/thumbnails/" + video + "/1.jpg");
    }
}
