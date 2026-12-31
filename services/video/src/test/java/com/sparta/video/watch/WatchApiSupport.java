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
 * The whole Video for the watch tests (VID-10, VID-11), one Spring context for every class: REST as the gateway calls
 * it (X-User-Id, X-Role), gRPC as GraphQL calls it (x-user-id, x-user-role), Redis for stream_start.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true",
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + WatchApiSupport.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
        "sparta.video.media.base-url=https://media.sparta.example",
})
@Import(TestAccount.class)
@ExtendWith(OutputCaptureExtension.class)
abstract class WatchApiSupport {

    static final String SERVER = "video-watch-test";

    VideoServiceGrpc.VideoServiceBlockingStub as(UUID user, String role, ManagedChannel channel) {
        Metadata headers = new Metadata();
        headers.put(CallerContext.USER_ID, user.toString());
        headers.put(CallerContext.USER_ROLE, role);
        return VideoServiceGrpc.newBlockingStub(channel).withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }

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
}
