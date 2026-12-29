package com.sparta.account.reset;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sparta.account.ContractSchema;
import com.sparta.account.jwt.TestKeys;
import com.sparta.account.password.PasswordHasher;
import com.sparta.account.reset.ResetStore.VerifyAnswer;
import com.sparta.account.session.RefreshTokens;
import com.sparta.account.signup.SignupCodes;
import com.sparta.account.signup.TestRedis;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.testing.ApiTest;
import com.sparta.platform.testing.ErrorSchema;

import io.micrometer.core.instrument.MeterRegistry;
import io.restassured.response.Response;

/**
 * POST /v1/password-resets/{resetId}/complete on a whole Account with PostgreSQL and Redis (ACC-10 AC-1 to AC-7, the
 * contract test, every status, a double click, Redis down, nothing secret in the logs). Each test makes its reset
 * token the way ACC-09 does, through the ResetStore (start, then verify with the right code), without the code email.
 * The outbox relay is off in the tests: the email row stays in the outbox table, where AC-1 reads it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class ResetCompleteApiTest {

    static final String PASSWORD = "Secret12";
    static final String NEW_PASSWORD = "Newpass34";
    static final String CODE = "123456";
    static final ObjectMapper JSON = new ObjectMapper();
    static final ContractSchema AUTH_TOKENS = ContractSchema.ofCommon("AuthTokens");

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
    static void disconnectRedis() {
        ((LettuceConnectionFactory) redis.getConnectionFactory()).destroy();
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate sql;

    @Autowired
    PasswordHasher passwords;

    @Autowired
    ResetStore store;

    @Autowired
    RefreshTokens tokens;

    @Autowired
    MeterRegistry meters;

    @BeforeEach
    void empty() {
        redis.execute(connection -> {
            connection.serverCommands().flushAll();
            return null;
        }, true);
        sql.update("DELETE FROM users");
        sql.update("DELETE FROM outbox");
    }

    // ── AC-1: 200 with tokens; login works with the new password; the email is in the outbox ──────────

    @Test
    @ApiTest("completePasswordReset")
    void ac1_theNewPasswordLogsInAndThePasswordChangedEmailIsInTheOutbox() throws Exception {
        String email = unique("ac1");
        UUID userId = customer(email);
        Reset reset = verifiedReset(email, userId);

        Response reply = complete(reset.id(), reset.token(), NEW_PASSWORD, NEW_PASSWORD);

        String body = reply.then().statusCode(200).extract().asString();
        AUTH_TOKENS.assertValid(body);
        assertThat(reply.jsonPath().getString("user.id")).isEqualTo(userId.toString());
        assertThat(reply.jsonPath().getString("home")).isEqualTo("CUSTOMER_DASHBOARD");
        assertThat(reply.jsonPath().getLong("refreshTokenExpiresInSec")).isEqualTo(1800);   // no Remember me
        login(email, NEW_PASSWORD).then().statusCode(200);
        login(email, PASSWORD).then().statusCode(401);

        Map<String, Object> row = sql.queryForMap("SELECT destination, aggregate_version, payload::text AS payload "
                + "FROM outbox WHERE aggregate_id = ?", userId);
        assertThat(row).containsEntry("destination", "email:password_changed").containsEntry("aggregate_version", 1L);
        JsonNode payload = JSON.readTree((String) row.get("payload"));
        assertThat(payload.path("to").asText()).isEqualTo(email);
        assertThat(payload.path("templateData").path("name").asText()).isEqualTo("Ann");
        assertThat(sql.queryForObject("SELECT password_changed_at IS NOT NULL FROM users WHERE id = ?",
                Boolean.class, userId)).isTrue();
    }

    // ── AC-2: a phone with Remember me → its refresh fails ───────────────────────────────────────────

    @Test
    @ApiTest("completePasswordReset")
    void ac2_aPhoneWithRememberMeIsLoggedOutAndThisDeviceStaysIn() {
        String email = unique("ac2");
        UUID userId = customer(email);
        String phone = login(email, PASSWORD, true).then().statusCode(200).extract().jsonPath()
                .getString("refreshToken");
        Reset reset = verifiedReset(email, userId);

        String laptop = complete(reset.id(), reset.token(), NEW_PASSWORD, NEW_PASSWORD).then().statusCode(200)
                .extract().jsonPath().getString("refreshToken");

        assertError(refresh(phone), 401, "SESSION_EXPIRED", null);
        refresh(laptop).then().statusCode(200);
        assertThat(redis.keys("session:*")).hasSize(1);
    }

    // ── AC-3: a locked email → login works at once ───────────────────────────────────────────────────

    @Test
    @ApiTest("completePasswordReset")
    void ac3_aLockedEmailLogsInAtOnceAndTheResetIsGone() {
        String email = unique("ac3");
        UUID userId = customer(email);
        for (int i = 0; i < 10 && login(email, "Wrong123").statusCode() != 429; i++) {
            // wrong passwords in a row until the email is locked (FR-LI-03)
        }
        login(email, PASSWORD).then().statusCode(429);   // locked: the right password too
        Reset reset = verifiedReset(email, userId);

        complete(reset.id(), reset.token(), NEW_PASSWORD, NEW_PASSWORD).then().statusCode(200);

        login(email, NEW_PASSWORD).then().statusCode(200);
        assertThat(redis.keys("fail:*")).isEmpty();
        assertThat(redis.keys("lock:*")).isEmpty();
        assertThat(redis.keys("reset:*")).isEmpty();
        assertThat(redis.keys("reset_id:*")).isEmpty();
        assertThat(redis.keys("reset_tok:*")).isEmpty();
    }

    // ── AC-4: a token past its 10 minutes → 401 ─────────────────────────────────────────────────────

    @Test
    @ApiTest("completePasswordReset")
    void ac4_aTokenPastItsTenMinutesIs401AndThePasswordStays() {
        String email = unique("ac4");
        UUID userId = customer(email);
        Reset reset = verifiedReset(email, userId);
        String tokenKey = ResetStore.tokenKey(RefreshTokens.hash(reset.token()));
        redis.expire(tokenKey, Duration.ofMillis(1));   // Redis ends it as at its 600 s
        waitFor(() -> !Boolean.TRUE.equals(redis.hasKey(tokenKey)));

        assertError(complete(reset.id(), reset.token(), NEW_PASSWORD, NEW_PASSWORD), 401, "RESET_TOKEN_INVALID",
                null);
        login(email, PASSWORD).then().statusCode(200);
    }

    // ── AC-5: suspended after the code → 403 ─────────────────────────────────────────────────────────

    @Test
    @ApiTest("completePasswordReset")
    void ac5_anAccountSuspendedAfterTheCodeIs403AndThePasswordStays() {
        String email = unique("ac5");
        UUID userId = customer(email);
        Reset reset = verifiedReset(email, userId);
        sql.update("UPDATE users SET status = 'SUSPENDED', version = version + 1 WHERE id = ?", userId);

        assertError(complete(reset.id(), reset.token(), NEW_PASSWORD, NEW_PASSWORD), 403, "ACCOUNT_SUSPENDED", null);
        assertThat(sql.queryForObject("SELECT password_changed_at IS NULL FROM users WHERE id = ?", Boolean.class,
                userId)).isTrue();
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox", Long.class)).isZero();
    }

    // ── AC-6: the current password → 400, and the token works for another try ───────────────────────

    @Test
    @ApiTest("completePasswordReset")
    void ac6_theCurrentPasswordIs400AndTheTokenStillWorks() {
        String email = unique("ac6");
        UUID userId = customer(email);
        Reset reset = verifiedReset(email, userId);

        assertError(complete(reset.id(), reset.token(), PASSWORD, PASSWORD), 400, "PASSWORD_SAME_AS_CURRENT",
                "newPassword");

        assertThat(redis.getExpire(ResetStore.tokenKey(RefreshTokens.hash(reset.token())))).isBetween(1L, 600L);
        complete(reset.id(), reset.token(), NEW_PASSWORD, NEW_PASSWORD).then().statusCode(200);
    }

    // ── AC-7: a vendor uploading → the reset succeeds; the upload's credential is Video's ─────────────

    @Test
    @ApiTest("completePasswordReset")
    void ac7_aVendorsResetSucceedsWithoutAskingVideo() throws Exception {
        String email = unique("ac7");
        UUID vendorId = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, vendor_name, password_hash, rights_accepted_at) "
                + "VALUES (?, 'VENDOR', 'ACTIVE', ?, ?, ?, now())", vendorId, email, "Films " + vendorId,
                passwords.hash(PASSWORD));
        Reset reset = verifiedReset(email, vendorId);

        // No Video stub runs here: a call to Video would fail open with a WARN; the reset makes none (A-12).
        Response reply = complete(reset.id(), reset.token(), NEW_PASSWORD, NEW_PASSWORD);

        reply.then().statusCode(200);
        assertThat(reply.jsonPath().getString("home")).isEqualTo("VENDOR_DASHBOARD");
        assertThat(JSON.readTree(outboxPayload(vendorId)).path("templateData").path("name").asText())
                .isEqualTo("Films " + vendorId);
    }

    // ── single use, each status ──────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("completePasswordReset")
    void aDoubleClickGives200OnceAnd401Once() throws Exception {
        String email = unique("double");
        UUID userId = customer(email);
        Reset reset = verifiedReset(email, userId);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> replies = new ArrayList<>();
        try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 2; i++) {
                replies.add(threads.submit(() -> {
                    go.await();
                    return complete(reset.id(), reset.token(), NEW_PASSWORD, NEW_PASSWORD).statusCode();
                }));
            }
            go.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> reply : replies) {
                statuses.add(reply.get());
            }
            assertThat(statuses).containsExactlyInAnyOrder(200, 401);
        }
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox", Long.class)).isEqualTo(1);
    }

    @Test
    @ApiTest("completePasswordReset")
    void aMissingTokenAWeakPasswordOrADifferentConfirmationIs400NamingTheField() {
        String email = unique("fields");
        UUID userId = customer(email);
        Reset reset = verifiedReset(email, userId);

        assertError(complete(reset.id(), null, NEW_PASSWORD, NEW_PASSWORD), 400, "FIELD_INVALID", "resetToken");
        assertError(complete(reset.id(), reset.token(), "abc12345", "abc12345"), 400, "FIELD_INVALID",
                "newPassword");
        assertError(complete(reset.id(), reset.token(), NEW_PASSWORD, null), 400, "FIELD_INVALID",
                "newPasswordConfirm");
        assertError(complete(reset.id(), reset.token(), NEW_PASSWORD, "Newpass35"), 400, "PASSWORD_MISMATCH",
                "newPasswordConfirm");
        Map<String, Object> extra = body(reset.token(), NEW_PASSWORD, NEW_PASSWORD);
        extra.put("rememberMe", true);
        assertError(given().port(port).contentType("application/json").body(extra)
                .post("/v1/password-resets/" + reset.id() + "/complete"), 400, "FIELD_INVALID", "rememberMe");

        complete(reset.id(), reset.token(), NEW_PASSWORD, NEW_PASSWORD).then().statusCode(200);   // still usable
    }

    @Test
    @ApiTest("completePasswordReset")
    void aMadeUpTokenOrOneOfAnotherResetIs401() {
        String email = unique("other");
        UUID userId = customer(email);
        Reset reset = verifiedReset(email, userId);

        assertError(complete(reset.id(), "not-a-token", NEW_PASSWORD, NEW_PASSWORD), 401, "RESET_TOKEN_INVALID",
                null);
        assertError(complete(reset.id(), tokens.newToken(), NEW_PASSWORD, NEW_PASSWORD), 401, "RESET_TOKEN_INVALID",
                null);
        assertError(complete(Ids.newId(), reset.token(), NEW_PASSWORD, NEW_PASSWORD), 401, "RESET_TOKEN_INVALID",
                null);
        login(email, PASSWORD).then().statusCode(200);
    }

    @Test
    @ApiTest("completePasswordReset")
    void aRemovedAccountOrAResetIdThatIsNotAUuidIs404() {
        String email = unique("removed");
        UUID userId = customer(email);
        Reset reset = verifiedReset(email, userId);
        sql.update("UPDATE users SET status = 'REMOVED', version = version + 1 WHERE id = ?", userId);

        assertError(complete(reset.id(), reset.token(), NEW_PASSWORD, NEW_PASSWORD), 404, "RESET_NOT_FOUND", null);
        assertError(given().port(port).contentType("application/json")
                .body(body(tokens.newToken(), NEW_PASSWORD, NEW_PASSWORD))
                .post("/v1/password-resets/not-a-reset/complete"), 404, "RESET_NOT_FOUND", null);
    }

    @Test
    @ApiTest("completePasswordReset")
    void accountRedisDownIs503() {
        Response reply;
        pause(redisContainer);
        try {
            reply = complete(Ids.newId(), tokens.newToken(), NEW_PASSWORD, NEW_PASSWORD);
        } finally {
            unpause(redisContainer);
        }

        assertError(reply, 503, "SERVICE_UNAVAILABLE", null);
    }

    // ── metric and logs ──────────────────────────────────────────────────────────────────────────────

    @Test
    void theMetricCountsEachResult() {
        double ok = count("ok");
        double same = count("same_password");
        double invalid = count("invalid_token");
        String email = unique("metric");
        UUID userId = customer(email);
        Reset reset = verifiedReset(email, userId);

        complete(reset.id(), reset.token(), PASSWORD, PASSWORD).then().statusCode(400);
        complete(reset.id(), reset.token(), NEW_PASSWORD, NEW_PASSWORD).then().statusCode(200);
        complete(reset.id(), reset.token(), NEW_PASSWORD, NEW_PASSWORD).then().statusCode(401);

        assertThat(count("same_password")).isEqualTo(same + 1);
        assertThat(count("ok")).isEqualTo(ok + 1);
        assertThat(count("invalid_token")).isEqualTo(invalid + 1);
    }

    @Test
    void noPasswordTokenOrEmailIsLogged(CapturedOutput output) {
        String email = unique("logs");
        UUID userId = customer(email);
        Reset reset = verifiedReset(email, userId);

        complete(reset.id(), reset.token(), NEW_PASSWORD, NEW_PASSWORD).then().statusCode(200);

        assertThat(output.getAll()).contains("password.reset").contains(userId.toString())
                .doesNotContain(NEW_PASSWORD).doesNotContain(reset.token())
                .doesNotContain(RefreshTokens.hash(reset.token())).doesNotContain(email);
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────

    record Reset(UUID id, String token) {
    }

    /** A reset of the email whose right code made a token, as ACC-09 leaves it (no code email here). */
    private Reset verifiedReset(String email, UUID userId) {
        UUID resetId = Ids.newId();
        store.start(resetId, email, userId, SignupCodes.hash(resetId, CODE));
        String token = tokens.newToken();
        assertThat(store.verify(resetId, SignupCodes.hash(resetId, CODE), RefreshTokens.hash(token)))
                .isEqualTo(new VerifyAnswer.Verified(userId));
        return new Reset(resetId, token);
    }

    private Response complete(UUID resetId, String token, String password, String confirm) {
        return given().port(port).contentType("application/json").body(body(token, password, confirm))
                .post("/v1/password-resets/" + resetId + "/complete");
    }

    private static Map<String, Object> body(String token, String password, String confirm) {
        Map<String, Object> body = new HashMap<>();
        body.put("resetToken", token);
        body.put("newPassword", password);
        body.put("newPasswordConfirm", confirm);
        return body;
    }

    private Response login(String email, String password) {
        return login(email, password, false);
    }

    private Response login(String email, String password, boolean rememberMe) {
        return given().port(port).contentType("application/json")
                .body(Map.of("email", email, "password", password, "rememberMe", rememberMe))
                .post("/v1/auth/login");
    }

    private Response refresh(String refreshToken) {
        return given().port(port).contentType("application/json")
                .body(Map.of("refreshToken", refreshToken, "active", true)).post("/v1/auth/refresh");
    }

    private String outboxPayload(UUID aggregateId) {
        return sql.queryForObject("SELECT payload::text FROM outbox WHERE aggregate_id = ?", String.class, aggregateId);
    }

    private double count(String result) {
        var counter = meters.find(ResetCompleteService.METRIC).tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    private UUID customer(String email) {
        UUID id = Ids.newId();
        String name = email.substring(0, email.indexOf('@')).replace('.', '_');
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name, password_hash) "
                + "VALUES (?, 'CUSTOMER', 'ACTIVE', ?, ?, 'Ann', 'Lee', ?)", id, email, name,
                passwords.hash(PASSWORD));
        return id;
    }

    private static void assertError(Response reply, int status, String code, String field) {
        String body = reply.then().statusCode(status).extract().asString();
        ErrorSchema.assertValid(body);
        assertThat(reply.jsonPath().getString("error.code")).isEqualTo(code);
        assertThat(reply.jsonPath().getString("error.field")).isEqualTo(field);
    }

    /** An address no other test uses, in lower case. */
    private static String unique(String test) {
        return test + "." + Ids.newId().toString().substring(24) + "@example.test";
    }

    private static void waitFor(BooleanSupplier done) {
        long deadline = System.nanoTime() + 15_000_000_000L;
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("not done within 15 s");
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted", e);
            }
        }
    }

    private static void pause(GenericContainer<?> container) {
        DockerClientFactory.instance().client().pauseContainerCmd(container.getContainerId()).exec();
    }

    private static void unpause(GenericContainer<?> container) {
        DockerClientFactory.instance().client().unpauseContainerCmd(container.getContainerId()).exec();
    }
}
