package com.sparta.account.session;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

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
import org.springframework.context.annotation.Import;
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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sparta.account.ContractSchema;
import com.sparta.account.jwt.Role;
import com.sparta.account.jwt.TestKeys;
import com.sparta.account.signup.TestRedis;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.testing.ApiTest;
import com.sparta.platform.testing.ErrorSchema;

import io.restassured.response.Response;

/**
 * POST /v1/auth/refresh on a whole Account with PostgreSQL and Redis (ACC-02 AC-1, AC-2, AC-5 to AC-13, the contract
 * test, one test per status, and no token in any log line). Login comes with ACC-06: a test inserts its user and
 * creates the session through SessionService. The repeat rule's 30 s use the service's clock, which a test moves on;
 * AC-3 and AC-4 (the session's life in real time) are RefreshSessionLifeApiTest's.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Import(RefreshApiTest.MovingClock.class)
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class RefreshApiTest {

    static final ContractSchema REFRESHED_TOKENS = ContractSchema.of("RefreshedTokens");
    static final ObjectMapper JSON = new ObjectMapper();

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

    /** The service's clock, moved on by the tests (the repeat window); Redis TTLs stay real time. */
    @TestConfiguration
    static class MovingClock {
        @Bean
        Clock clock() {
            return new SessionServiceTest.MutableClock();
        }
    }

    /** The test's own connection: the app's gives up after 200 ms (its setting), too short for a busy test machine. */
    static StringRedisTemplate redis;

    @BeforeAll
    static void connectRedis() {
        redis = TestRedis.template(redisContainer);
    }

    @AfterAll
    static void disconnectRedis() {
        ((LettuceConnectionFactory) redis.getConnectionFactory()).destroy();
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate sql;

    @Autowired
    SessionService sessions;

    @Autowired
    Clock clock;

    @BeforeEach
    void empty() {
        redis.execute(connection -> {
            connection.serverCommands().flushAll();
            return null;
        }, true);
        sql.update("DELETE FROM users");
    }

    // ── AC-1: new tokens; once the new refresh token is used the old one never works ──────────────────

    @Test
    @ApiTest("refresh")
    void ac1_aRefreshGivesNewTokensAndTheOldOneNeverWorksOnceTheNewOneIsUsed() throws Exception {
        UUID user = user(Role.CUSTOMER, "ACTIVE");
        Tokens first = sessions.create(user, Role.CUSTOMER, false);

        Response reply = refresh(first.refreshToken(), true);

        String body = reply.then().statusCode(200).extract().asString();
        REFRESHED_TOKENS.assertValid(body);
        String next = reply.jsonPath().getString("refreshToken");
        assertThat(next).hasSize(43).isNotEqualTo(first.refreshToken());
        assertThat(reply.jsonPath().getLong("accessTokenExpiresInSec")).isEqualTo(60);
        assertThat(reply.jsonPath().getLong("refreshTokenExpiresInSec")).isEqualTo(1800);
        assertThat(claims(reply.jsonPath().getString("accessToken"))).containsEntry("sub", user.toString())
                .containsEntry("role", "CUSTOMER");
        assertThat(reply.header("Cache-Control")).contains("no-store");

        assertThat(refresh(next, true).statusCode()).isEqualTo(200);
        assertError(refresh(first.refreshToken(), true), 401, "REFRESH_TOKEN_REUSED", null);
    }

    // ── AC-2: an old token rotated more than 30 s ago ends every session ───────────────────────────────

    @Test
    @ApiTest("refresh")
    void ac2_anOldTokenRotatedMoreThan30SecondsAgoEndsEverySession() {
        UUID user = user(Role.CUSTOMER, "ACTIVE");
        Tokens stolen = sessions.create(user, Role.CUSTOMER, false);
        Tokens laptop = sessions.create(user, Role.CUSTOMER, false);
        String current = refresh(stolen.refreshToken(), true).jsonPath().getString("refreshToken");
        advance(31);

        assertError(refresh(stolen.refreshToken(), true), 401, "REFRESH_TOKEN_REUSED", null);

        assertError(refresh(current, true), 401, "SESSION_EXPIRED", null);
        assertError(refresh(laptop.refreshToken(), true), 401, "SESSION_EXPIRED", null);
        assertThat(redis.keys("session:*")).isEmpty();
    }

    // ── AC-5, AC-6: the user as the database has them now ────────────────────────────────────────────

    @Test
    @ApiTest("refresh")
    void ac5_aSuspendedUserGets403AndTheSessionIsDeleted() {
        UUID user = user(Role.VENDOR, "ACTIVE");
        Tokens tokens = sessions.create(user, Role.VENDOR, false);
        sql.update("UPDATE users SET status = 'SUSPENDED', version = version + 1 WHERE id = ?", user);

        assertError(refresh(tokens.refreshToken(), true), 403, "ACCOUNT_SUSPENDED", null);

        assertThat(redis.keys("session:*")).isEmpty();
        assertThat(redis.keys("rt:*")).isEmpty();
    }

    @Test
    @ApiTest("refresh")
    void aSessionMadeBeforeAPasswordChangeIs401AndDeleted() {   // ACC-10's backstop (FR-FP-06), e.g. a phone
        UUID user = user(Role.CUSTOMER, "ACTIVE");
        Tokens phone = sessions.create(user, Role.CUSTOMER, true);
        sql.update("UPDATE users SET password_changed_at = now() + interval '1 second', version = version + 1 "
                + "WHERE id = ?", user);   // a reset whose Redis clean-up was missed

        assertError(refresh(phone.refreshToken(), true), 401, "SESSION_EXPIRED", null);

        assertThat(redis.keys("session:*")).isEmpty();
        assertThat(redis.keys("rt:*")).isEmpty();
    }

    @Test
    @ApiTest("refresh")
    void ac6_aChangedRoleIsInTheNewAccessToken() throws Exception {
        UUID user = user(Role.CUSTOMER, "ACTIVE");
        Tokens tokens = sessions.create(user, Role.CUSTOMER, false);
        sql.update("UPDATE users SET role = 'VENDOR', vendor_name = 'New Films', version = version + 1 WHERE id = ?",
                user);

        Response reply = refresh(tokens.refreshToken(), true);

        assertThat(claims(reply.then().statusCode(200).extract().jsonPath().getString("accessToken")))
                .containsEntry("role", "VENDOR");
    }

    // ── AC-7: one Super Admin session ──────────────────────────────────────────────────────────────

    @Test
    @ApiTest("refresh")
    void ac7_aSuperAdminLoginOnDeviceBEndsDeviceA() {
        UUID admin = user(Role.SUPER_ADMIN, "ACTIVE");
        Tokens deviceA = sessions.create(admin, Role.SUPER_ADMIN, false);
        Tokens deviceB = sessions.create(admin, Role.SUPER_ADMIN, false);

        assertError(refresh(deviceA.refreshToken(), true), 401, "SESSION_EXPIRED", null);
        assertThat(refresh(deviceB.refreshToken(), true).statusCode()).isEqualTo(200);
    }

    // ── AC-8: two parallel refreshes with one token ────────────────────────────────────────────────

    @Test
    @ApiTest("refresh")
    void ac8_twoParallelRefreshesAreBothAnsweredAndExactlyOneNewTokenWorks() throws Exception {
        UUID user = user(Role.CUSTOMER, "ACTIVE");
        Tokens tokens = sessions.create(user, Role.CUSTOMER, false);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Response>> both = new ArrayList<>();
        try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 2; i++) {
                both.add(threads.submit(() -> {
                    go.await();
                    return refresh(tokens.refreshToken(), true);
                }));
            }
            go.countDown();
            List<String> next = new ArrayList<>();
            for (Future<Response> reply : both) {
                next.add(reply.get().then().statusCode(200).extract().jsonPath().getString("refreshToken"));
            }

            // The session's one working token is the one whose hash it holds; the other was cancelled.
            String working = redis.opsForHash().get(redis.keys("session:*").iterator().next(), "refreshHash")
                    .toString();
            String good = RefreshTokens.hash(next.get(0)).equals(working) ? next.get(0) : next.get(1);
            String cancelled = good.equals(next.get(0)) ? next.get(1) : next.get(0);
            assertThat(RefreshTokens.hash(good)).isEqualTo(working);

            String latest = refresh(good, true).then().statusCode(200).extract().jsonPath().getString("refreshToken");
            assertError(refresh(cancelled, true), 401, "REFRESH_TOKEN_REUSED", null);
            assertError(refresh(latest, true), 401, "SESSION_EXPIRED", null);
        }
    }

    // ── AC-9: Account Redis down ──────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("refresh")
    void ac9_redisStoppedIs503ServiceUnavailable() {
        UUID user = user(Role.CUSTOMER, "ACTIVE");
        Tokens tokens = sessions.create(user, Role.CUSTOMER, false);
        Response reply;
        pause(redisContainer);
        try {
            reply = refresh(tokens.refreshToken(), true);
        } finally {
            unpause(redisContainer);
        }

        assertError(reply, 503, "SERVICE_UNAVAILABLE", null);
    }

    // ── AC-10 to AC-13: the one repeat of a lost answer (CR-17) ─────────────────────────────────────

    @Test
    @ApiTest("refresh")
    void ac10_aLostAnswerRepeatedAfter10SecondsGivesNewTokensAndTheSessionGoesOn() {
        UUID user = user(Role.CUSTOMER, "ACTIVE");
        Tokens tokens = sessions.create(user, Role.CUSTOMER, false);
        refresh(tokens.refreshToken(), true).then().statusCode(200);   // its answer is lost
        advance(10);

        Response again = refresh(tokens.refreshToken(), true);

        String next = again.then().statusCode(200).extract().jsonPath().getString("refreshToken");
        REFRESHED_TOKENS.assertValid(again.asString());
        assertThat(refresh(next, true).statusCode()).isEqualTo(200);
    }

    @Test
    @ApiTest("refresh")
    void ac11_anOldTokenWhoseReplacementWasUsedIsReuseWithin30Seconds() {
        UUID user = user(Role.CUSTOMER, "ACTIVE");
        Tokens tokens = sessions.create(user, Role.CUSTOMER, false);
        String next = refresh(tokens.refreshToken(), true).jsonPath().getString("refreshToken");
        String latest = refresh(next, true).jsonPath().getString("refreshToken");
        advance(5);

        assertError(refresh(tokens.refreshToken(), true), 401, "REFRESH_TOKEN_REUSED", null);
        assertError(refresh(latest, true), 401, "SESSION_EXPIRED", null);
    }

    @Test
    @ApiTest("refresh")
    void ac12_aTokenRepeatedOnceIsReuseTheThirdTime() {
        UUID user = user(Role.CUSTOMER, "ACTIVE");
        Tokens tokens = sessions.create(user, Role.CUSTOMER, false);
        refresh(tokens.refreshToken(), true).then().statusCode(200);
        advance(5);
        String repeated = refresh(tokens.refreshToken(), true).then().statusCode(200).extract().jsonPath()
                .getString("refreshToken");
        advance(5);

        assertError(refresh(tokens.refreshToken(), true), 401, "REFRESH_TOKEN_REUSED", null);
        assertError(refresh(repeated, true), 401, "SESSION_EXPIRED", null);
    }

    @Test
    @ApiTest("refresh")
    void ac13_aReplacementCancelledByARepeatIsReuse() {
        UUID user = user(Role.CUSTOMER, "ACTIVE");
        Tokens tokens = sessions.create(user, Role.CUSTOMER, false);
        String lost = refresh(tokens.refreshToken(), true).jsonPath().getString("refreshToken");
        advance(5);
        String repeated = refresh(tokens.refreshToken(), true).jsonPath().getString("refreshToken");

        assertError(refresh(lost, true), 401, "REFRESH_TOKEN_REUSED", null);
        assertError(refresh(repeated, true), 401, "SESSION_EXPIRED", null);
    }

    // ── each status of the operation ────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("refresh")
    void aTokenThatIsNot43Base64urlCharactersIs400NamingIt() {
        assertError(refresh("short", true), 400, "FIELD_INVALID", "refreshToken");
        assertError(refresh("A".repeat(42) + "+", true), 400, "FIELD_INVALID", "refreshToken");
        assertError(post(Map.of("active", true)), 400, "FIELD_INVALID", "refreshToken");
    }

    @Test
    @ApiTest("refresh")
    void aMissingOrWrongActiveIs400NamingIt() {
        assertError(post(Map.of("refreshToken", "A".repeat(43))), 400, "FIELD_INVALID", "active");
        assertError(post(Map.of("refreshToken", "A".repeat(43), "active", "maybe")), 400, "FIELD_INVALID", "active");
    }

    @Test
    @ApiTest("refresh")
    void anUnknownFieldIs400NamingIt() {
        assertError(post(Map.of("refreshToken", "A".repeat(43), "active", true, "rememberMe", true)), 400,
                "FIELD_INVALID", "rememberMe");
    }

    @Test
    @ApiTest("refresh")
    void anUnknownTokenIs401SessionExpired() {
        assertError(refresh(new RefreshTokens().newToken(), false), 401, "SESSION_EXPIRED", null);
    }

    // ── never in logs ─────────────────────────────────────────────────────────────────────────────

    @Test
    void noRefreshTokenOrHashIsEverLogged(CapturedOutput output) {
        UUID user = user(Role.CUSTOMER, "ACTIVE");
        Tokens tokens = sessions.create(user, Role.CUSTOMER, false);
        String next = refresh(tokens.refreshToken(), true).jsonPath().getString("refreshToken");
        advance(31);
        refresh(tokens.refreshToken(), true);   // reuse: a WARN line

        assertThat(output.getAll()).contains("session.reuse")
                .doesNotContain(tokens.refreshToken()).doesNotContain(RefreshTokens.hash(tokens.refreshToken()))
                .doesNotContain(next).doesNotContain(RefreshTokens.hash(next));
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────

    UUID user(Role role, String status) {
        UUID id = Ids.newId();
        String name = id.toString().substring(24);   // the random end: a UUIDv7 starts with the time
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name, vendor_name, "
                + "password_hash) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", id, role.name(), status, name + "@example.test",
                role == Role.CUSTOMER ? "u_" + name : null, role == Role.CUSTOMER ? "Mia" : null,
                role == Role.CUSTOMER ? "Kim" : null, role == Role.VENDOR ? "Films " + name : null,
                "$argon2id$v=19$m=19456,t=2,p=1$c2FsdA$aGFzaA");   // a made-up hash: only its form matters
        return id;
    }

    void advance(long seconds) {
        ((SessionServiceTest.MutableClock) clock).advance(seconds);
    }

    Response refresh(String refreshToken, boolean active) {
        return post(Map.of("refreshToken", refreshToken, "active", active));
    }

    Response post(Map<String, Object> body) {
        return given().port(port).contentType("application/json").body(body).post("/v1/auth/refresh");
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> claims(String jwt) throws Exception {
        String payload = jwt.split("\\.")[1];
        return JSON.readValue(new String(Base64.getUrlDecoder().decode(payload), StandardCharsets.UTF_8), Map.class);
    }

    static void assertError(Response reply, int status, String code, String field) {
        String body = reply.then().statusCode(status).extract().asString();
        ErrorSchema.assertValid(body);
        assertThat(reply.jsonPath().getString("error.code")).isEqualTo(code);
        if (field != null) {
            assertThat(reply.jsonPath().getString("error.field")).isEqualTo(field);
        }
    }

    static void pause(GenericContainer<?> container) {
        DockerClientFactory.instance().client().pauseContainerCmd(container.getContainerId()).exec();
    }

    static void unpause(GenericContainer<?> container) {
        DockerClientFactory.instance().client().unpauseContainerCmd(container.getContainerId()).exec();
    }
}
