package com.sparta.account.logout;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.account.jwt.Role;
import com.sparta.account.jwt.TestKeys;
import com.sparta.account.session.SessionService;
import com.sparta.account.session.Tokens;
import com.sparta.account.signup.TestRedis;
import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.contracts.test.GrpcStub;
import com.sparta.contracts.video.v1.HasActiveUploadResponse;
import com.sparta.contracts.video.v1.VideoLookupServiceGrpc;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.grpc.client.ClientPolicies;
import com.sparta.platform.grpc.client.GrpcClients;
import com.sparta.platform.testing.AccessTest;
import com.sparta.platform.testing.ApiTest;
import com.sparta.platform.testing.ErrorSchema;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;

/**
 * POST /v1/auth/logout and /v1/auth/logout-all on a whole Account with PostgreSQL, Redis and a stand-in for Video
 * (ACC-07 AC-1 to AC-5, another user's token, the caller headers, one test per status, the metric and the log). The
 * gateway is not here: the tests send X-User-Id and X-Role as it would after checking the access token.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class LogoutApiTest {

    static final GrpcStub VIDEO = GrpcStub.of(VideoLookupServiceGrpc.class);

    /** The app's client to Video, with caller account's real policy, on the stand-in's channel. */
    @TestConfiguration
    static class VideoStandIn {

        @Bean(destroyMethod = "close")
        GrpcClients grpcClientsToTheStandIn() {
            return new GrpcClients("account", ClientPolicies.load(), target -> VIDEO.channel(),
                    new SimpleMeterRegistry());
        }
    }

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redisContainer = TestRedis.create();

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        registry.add("sparta.account.jwt.key-set-file", TestKeys::keySetFile);
    }

    /** The test's own connection: the app's gives up after 200 ms (its setting), too short for a busy test machine. */
    static StringRedisTemplate redis;

    @BeforeAll
    static void connectRedis() {
        redis = TestRedis.template(redisContainer);
    }

    @AfterAll
    static void closeAll() {
        ((LettuceConnectionFactory) redis.getConnectionFactory()).destroy();
        VIDEO.close();
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate sql;

    @Autowired
    SessionService sessions;

    @Autowired
    MeterRegistry meters;

    @BeforeEach
    void empty() {
        redis.execute(connection -> {
            connection.serverCommands().flushAll();
            return null;
        }, true);
        sql.update("DELETE FROM outbox");
        sql.update("DELETE FROM users");
        uploading(false);
        VIDEO.delay(VideoLookupServiceGrpc.getHasActiveUploadMethod(), Duration.ZERO);
    }

    // ── AC-1: logout ends this device's session only ────────────────────────────────────────────────

    @Test
    @ApiTest("logout")
    @AccessTest(value = "logout", role = "CUSTOMER")
    void ac1_deviceALogsOut_AsRefreshFails_BsWorks() {
        UUID mia = user(Role.CUSTOMER);
        Tokens a = sessions.create(mia, Role.CUSTOMER, false);
        Tokens b = sessions.create(mia, Role.CUSTOMER, false);
        int videoCalls = videoCalls();
        double before = logouts("one", "ok");

        logout(as(mia, "CUSTOMER"), a.refreshToken()).then().statusCode(204);

        assertError(refresh(a.refreshToken()), 401, "SESSION_EXPIRED", null);
        refresh(b.refreshToken()).then().statusCode(200);
        assertThat(videoCalls()).as("a customer never uploads: Video isn't asked").isEqualTo(videoCalls);
        assertThat(logouts("one", "ok")).isEqualTo(before + 1);
    }

    // ── AC-2: logout-all ends every session ─────────────────────────────────────────────────────────

    @Test
    @ApiTest("logoutAll")
    @AccessTest(value = "logoutAll", role = "CUSTOMER")
    void ac2_logoutAllEndsBothDevices() {
        UUID mia = user(Role.CUSTOMER);
        Tokens a = sessions.create(mia, Role.CUSTOMER, false);
        Tokens b = sessions.create(mia, Role.CUSTOMER, true);
        UUID other = user(Role.CUSTOMER);
        Tokens others = sessions.create(other, Role.CUSTOMER, false);
        double before = logouts("all", "ok");

        logoutAll(as(mia, "CUSTOMER")).then().statusCode(204);

        assertError(refresh(a.refreshToken()), 401, "SESSION_EXPIRED", null);
        assertError(refresh(b.refreshToken()), 401, "SESSION_EXPIRED", null);
        refresh(others.refreshToken()).then().statusCode(200);
        assertThat(logouts("all", "ok")).isEqualTo(before + 1);
    }

    @Test
    @ApiTest("logoutAll")
    void logoutAllFromADeviceWhoseSessionAlreadyEndedStillEndsTheOthers() {
        UUID mia = user(Role.CUSTOMER);
        Tokens a = sessions.create(mia, Role.CUSTOMER, false);
        Tokens b = sessions.create(mia, Role.CUSTOMER, false);
        logout(as(mia, "CUSTOMER"), a.refreshToken()).then().statusCode(204);

        logoutAll(as(mia, "CUSTOMER")).then().statusCode(204);
        logoutAll(as(mia, "CUSTOMER")).then().statusCode(204);   // safe to repeat

        assertError(refresh(b.refreshToken()), 401, "SESSION_EXPIRED", null);
        assertThat(redis.keys("session:*")).isEmpty();
    }

    // ── AC-3: a vendor uploading can't log out ──────────────────────────────────────────────────────

    @Test
    @ApiTest("logout")
    void ac3_aVendorWithAnUploadGets409AndTheSessionStays() {
        UUID kim = user(Role.VENDOR);
        Tokens t = sessions.create(kim, Role.VENDOR, false);
        uploading(true);
        double before = logouts("one", "upload_in_progress");

        assertError(logout(as(kim, "VENDOR"), t.refreshToken()), 409, "UPLOAD_IN_PROGRESS", null);

        assertThat(VIDEO.requests(VideoLookupServiceGrpc.getHasActiveUploadMethod()))
                .contains(IdRequest.newBuilder().setId(kim.toString()).build());
        refresh(t.refreshToken()).then().statusCode(200);
        assertThat(logouts("one", "upload_in_progress")).isEqualTo(before + 1);
    }

    @Test
    @ApiTest("logoutAll")
    void ac3_aVendorWithAnUploadCantLogOutEverywhereEither() {
        UUID kim = user(Role.VENDOR);
        Tokens t = sessions.create(kim, Role.VENDOR, false);
        uploading(true);

        assertError(logoutAll(as(kim, "VENDOR")), 409, "UPLOAD_IN_PROGRESS", null);
        refresh(t.refreshToken()).then().statusCode(200);
    }

    @Test
    void aVendorWithNoUploadLogsOut() {
        UUID kim = user(Role.VENDOR);
        Tokens t = sessions.create(kim, Role.VENDOR, false);

        logout(as(kim, "VENDOR"), t.refreshToken()).then().statusCode(204);
        assertError(refresh(t.refreshToken()), 401, "SESSION_EXPIRED", null);
    }

    // ── AC-4: Video too slow → the logout goes ahead ────────────────────────────────────────────────

    @Test
    @ApiTest("logout")
    void ac4_videoTimesOut_theVendorStillLogsOutWithAWarning(CapturedOutput output) {
        UUID kim = user(Role.VENDOR);
        Tokens t = sessions.create(kim, Role.VENDOR, false);
        uploading(true);
        VIDEO.delay(VideoLookupServiceGrpc.getHasActiveUploadMethod(), Duration.ofMillis(1500));

        logout(as(kim, "VENDOR"), t.refreshToken()).then().statusCode(204);

        assertError(refresh(t.refreshToken()), 401, "SESSION_EXPIRED", null);
        assertThat(output.getAll()).contains("upload_check.failed_open").contains("DEADLINE_EXCEEDED");
    }

    // ── AC-5: safe to repeat ────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("logout")
    void ac5_anAlreadyEndedOrUnknownTokenIsStill204() {
        UUID mia = user(Role.CUSTOMER);
        Tokens a = sessions.create(mia, Role.CUSTOMER, false);
        logout(as(mia, "CUSTOMER"), a.refreshToken()).then().statusCode(204);

        logout(as(mia, "CUSTOMER"), a.refreshToken()).then().statusCode(204);
        logout(as(mia, "CUSTOMER"), "A".repeat(43)).then().statusCode(204);   // never issued
    }

    // ── security: a session ends only by its own user ───────────────────────────────────────────────

    @Test
    @ApiTest("logout")
    void anotherUsersRefreshTokenEndsNothing_andTheReplyIsTheSame() {
        UUID mia = user(Role.CUSTOMER);
        UUID eve = user(Role.CUSTOMER);
        Tokens mias = sessions.create(mia, Role.CUSTOMER, false);
        Tokens eves = sessions.create(eve, Role.CUSTOMER, false);

        logout(as(eve, "CUSTOMER"), mias.refreshToken()).then().statusCode(204);

        refresh(mias.refreshToken()).then().statusCode(200);
        refresh(eves.refreshToken()).then().statusCode(200);   // nor the caller's own
    }

    @Test
    void theSuperAdminLogsOutWithoutAskingVideo() {
        UUID admin = user(Role.SUPER_ADMIN);
        Tokens t = sessions.create(admin, Role.SUPER_ADMIN, false);
        uploading(true);   // even if Video said so, an admin never uploads
        int videoCalls = videoCalls();

        logout(as(admin, "SUPER_ADMIN"), t.refreshToken()).then().statusCode(204);
        logoutAll(as(admin, "SUPER_ADMIN")).then().statusCode(204);

        assertThat(videoCalls()).isEqualTo(videoCalls);
    }

    // ── the caller headers (D23 a) ──────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("logout")
    @ApiTest("logoutAll")
    @AccessTest(value = "logout", role = AccessTest.NO_TOKEN)   // at Account: no gateway headers
    @AccessTest(value = "logoutAll", role = AccessTest.NO_TOKEN)
    void withoutTheGatewaysHeadersIs401() {
        UUID mia = user(Role.CUSTOMER);
        Tokens t = sessions.create(mia, Role.CUSTOMER, false);
        RequestSpecification none = given().port(port);

        assertError(logout(none, t.refreshToken()), 401, "UNAUTHENTICATED", null);
        assertError(logoutAll(given().port(port)), 401, "UNAUTHENTICATED", null);
        assertError(logout(given().port(port).header("X-User-Id", mia.toString()), t.refreshToken()), 401,
                "UNAUTHENTICATED", null);
        assertError(logout(given().port(port).header("X-User-Id", "not-a-uuid").header("X-Role", "CUSTOMER"),
                t.refreshToken()), 401, "UNAUTHENTICATED", null);
        assertError(logoutAll(given().port(port).header("X-User-Id", mia.toString()).header("X-Role", "KING")), 401,
                "UNAUTHENTICATED", null);
        assertError(logout(given().port(port).header("X-Role", "CUSTOMER"), null), 401, "UNAUTHENTICATED", null);

        refresh(t.refreshToken()).then().statusCode(200);
    }

    // ── the body (D20 a) ────────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("logout")
    void aRefreshTokenThatIsNotOneIs400() {
        UUID mia = user(Role.CUSTOMER);

        assertError(logout(as(mia, "CUSTOMER"), "short"), 400, "FIELD_INVALID", "refreshToken");
        assertError(logout(as(mia, "CUSTOMER"), "A".repeat(42) + "!"), 400, "FIELD_INVALID", "refreshToken");
        assertError(as(mia, "CUSTOMER").contentType("application/json").body(Map.of())
                .post("/v1/auth/logout"), 400, "FIELD_INVALID", "refreshToken");
        assertError(as(mia, "CUSTOMER").contentType("application/json").post("/v1/auth/logout"), 400,
                "FIELD_INVALID", "refreshToken");   // no body at all
    }

    @Test
    @ApiTest("logout")
    void anUnknownFieldIs400() {
        UUID mia = user(Role.CUSTOMER);
        Tokens t = sessions.create(mia, Role.CUSTOMER, false);

        Response reply = as(mia, "CUSTOMER").contentType("application/json")
                .body(Map.of("refreshToken", t.refreshToken(), "active", true)).post("/v1/auth/logout");

        assertThat(reply.statusCode()).isEqualTo(400);
        ErrorSchema.assertValid(reply.asString());
        assertThat(reply.jsonPath().getString("error.code")).isEqualTo("FIELD_INVALID");
        refresh(t.refreshToken()).then().statusCode(200);
    }

    // ── 503 ─────────────────────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("logout")
    @ApiTest("logoutAll")
    void redisDownIs503() {
        UUID mia = user(Role.CUSTOMER);
        Tokens t = sessions.create(mia, Role.CUSTOMER, false);

        Response one;
        Response all;
        DockerClientFactory.instance().client().pauseContainerCmd(redisContainer.getContainerId()).exec();
        try {
            one = logout(as(mia, "CUSTOMER"), t.refreshToken());
            all = logoutAll(as(mia, "CUSTOMER"));
        } finally {
            DockerClientFactory.instance().client().unpauseContainerCmd(redisContainer.getContainerId()).exec();
        }
        assertError(one, 503, "SERVICE_UNAVAILABLE", null);
        assertError(all, 503, "SERVICE_UNAVAILABLE", null);
    }

    // ── the log ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    void theLogNamesTheUserAndKind_neverTheRefreshToken(CapturedOutput output) {
        UUID mia = user(Role.CUSTOMER);
        Tokens t = sessions.create(mia, Role.CUSTOMER, false);

        logout(as(mia, "CUSTOMER"), t.refreshToken()).then().statusCode(204);
        logoutAll(as(mia, "CUSTOMER")).then().statusCode(204);

        assertThat(output.getAll()).contains("\"logout\"").contains(mia.toString()).contains("\"one\"")
                .contains("\"all\"").doesNotContain(t.refreshToken());
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    private RequestSpecification as(UUID userId, String role) {
        return given().port(port).header("X-User-Id", userId.toString()).header("X-Role", role);
    }

    private static Response logout(RequestSpecification as, String refreshToken) {
        return as.contentType("application/json")
                .body(refreshToken == null ? Map.of() : Map.of("refreshToken", refreshToken)).post("/v1/auth/logout");
    }

    private static Response logoutAll(RequestSpecification as) {
        return as.post("/v1/auth/logout-all");
    }

    private Response refresh(String refreshToken) {
        return given().port(port).contentType("application/json")
                .body(Map.of("refreshToken", refreshToken, "active", true)).post("/v1/auth/refresh");
    }

    private static void uploading(boolean active) {
        VIDEO.answer(VideoLookupServiceGrpc.getHasActiveUploadMethod(),
                request -> HasActiveUploadResponse.newBuilder().setActive(active).build());
    }

    private static int videoCalls() {
        return VIDEO.calls(VideoLookupServiceGrpc.getHasActiveUploadMethod()).size();
    }

    private double logouts(String kind, String result) {
        return meters.counter(LogoutService.METRIC, "kind", kind, "result", result).count();
    }

    /** An active user of the role, so a refresh of their session goes on. */
    private UUID user(Role role) {
        UUID id = Ids.newId();
        String tag = id.toString().substring(24);   // the random end: ids made together share their start
        switch (role) {
            case CUSTOMER -> sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name) "
                    + "VALUES (?, 'CUSTOMER', 'ACTIVE', ?, ?, 'Mia', 'Kim')", id, tag + "@example.test", "u_" + tag);
            case VENDOR -> sql.update("INSERT INTO users (id, role, status, email, vendor_name) "
                    + "VALUES (?, 'VENDOR', 'ACTIVE', ?, 'Kim Films')", id, tag + "@example.test");
            case SUPER_ADMIN -> sql.update("INSERT INTO users (id, role, status, email) "
                    + "VALUES (?, 'SUPER_ADMIN', 'ACTIVE', ?)", id, tag + "@example.test");
        }
        return id;
    }

    private static void assertError(Response reply, int status, String code, String field) {
        String body = reply.then().statusCode(status).extract().asString();
        ErrorSchema.assertValid(body);
        assertThat(reply.jsonPath().getString("error.code")).isEqualTo(code);
        assertThat(reply.jsonPath().getString("error.field")).isEqualTo(field);
    }
}
