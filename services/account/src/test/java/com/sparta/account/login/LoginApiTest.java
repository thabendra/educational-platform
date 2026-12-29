package com.sparta.account.login;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntToLongFunction;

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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sparta.account.ContractSchema;
import com.sparta.account.jwt.TestKeys;
import com.sparta.account.password.PasswordHasher;
import com.sparta.account.signup.AccountSignupProperties;
import com.sparta.account.signup.TestRedis;
import com.sparta.account.signup.TestSignupSettings;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.testing.ApiTest;
import com.sparta.platform.testing.ErrorSchema;

import io.micrometer.core.instrument.MeterRegistry;
import io.restassured.response.Response;

/**
 * POST /v1/auth/login on a whole Account with PostgreSQL and Redis (ACC-06 AC-1 to AC-8, the contract test, one test
 * per status, the timing of AC-2, nothing secret in the logs). Accounts are inserted directly, with hashes made by the
 * service's own PasswordHasher.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class LoginApiTest {

    static final String PASSWORD = "Secret12";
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
    MeterRegistry meters;

    /** One hash of PASSWORD for every account: hashing takes about 100 ms. */
    String hash;

    @BeforeEach
    void empty() {
        redis.execute(connection -> {
            connection.serverCommands().flushAll();
            return null;
        }, true);
        sql.update("DELETE FROM outbox");
        sql.update("DELETE FROM users");
        if (hash == null) {
            hash = passwords.hash(PASSWORD);
        }
    }

    // ── AC-1: an active customer with Remember me → 200, a 30-day session ───────────────────────────

    @Test
    @ApiTest("login")
    void ac1_aCustomerWithRememberMeGets200AndASessionOf30Days() throws Exception {
        UUID id = customer("mia@example.test", "ACTIVE");
        double before = logins("ok");

        Response reply = login("mia@example.test", PASSWORD, true);

        String body = reply.then().statusCode(200).header("Cache-Control", "no-store").extract().asString();
        AUTH_TOKENS.assertValid(body);
        assertThat(reply.jsonPath().getLong("refreshTokenExpiresInSec")).isEqualTo(2_592_000);
        assertThat(reply.jsonPath().getLong("accessTokenExpiresInSec")).isEqualTo(60);
        assertThat(reply.jsonPath().getString("user.id")).isEqualTo(id.toString());
        assertThat(reply.jsonPath().getString("user.username")).isEqualTo("mia_k");
        assertThat(reply.jsonPath().getString("home")).isEqualTo("CUSTOMER_DASHBOARD");
        assertThat(body).doesNotContain("mia@example.test").doesNotContain("argon2");
        assertThat(claims(reply.jsonPath().getString("accessToken"))).containsEntry("sub", id.toString())
                .containsEntry("role", "CUSTOMER");
        assertThat(redis.getExpire(onlySession())).isBetween(2_591_990L, 2_592_000L);

        Map<String, Object> row = sql.queryForMap("SELECT last_login_at, version FROM users WHERE id = ?", id);
        assertThat(((Timestamp) row.get("last_login_at")).toInstant()).isAfter(Instant.now().minusSeconds(60));
        assertThat(row.get("version")).isEqualTo(1L);
        assertThat(logins("ok")).isEqualTo(before + 1);
    }

    @Test
    @ApiTest("login")
    void aCustomerWithoutRememberMeGetsThe30MinuteRule_andTheEmailIsComparedInLowerCase() {
        customer("Mia@Example.test", "ACTIVE");

        Response reply = login("  MIA@example.TEST ", PASSWORD, null);

        assertThat(reply.then().statusCode(200).extract().jsonPath().getLong("refreshTokenExpiresInSec"))
                .isEqualTo(1800);
        assertThat(redis.getExpire(onlySession())).isBetween(1790L, 1800L);
    }

    // ── AC-2: unknown email, wrong password, removed account → the same 401 in the same time ─────────

    @Test
    @ApiTest("login")
    void ac2_anUnknownEmailAWrongPasswordAndARemovedAccountGetTheSame401InTheSameTime() {
        customer("known@example.test", "ACTIVE");
        customer("removed@example.test", "REMOVED");

        List<String> bodies = new ArrayList<>();
        for (String email : List.of("nobody@example.test", "known@example.test", "removed@example.test")) {
            Response reply = login(email, "Wrong123", false);
            assertError(reply, 401, "INVALID_CREDENTIALS", null);
            bodies.add(reply.jsonPath().getString("error.code") + "|" + reply.jsonPath().getString("error.message")
                    + "|" + reply.jsonPath().getString("error.field") + "|" + reply.jsonPath().getMap("error.details"));
            redis.delete(redis.keys("fail:*"));
        }
        assertThat(bodies).as("only the requestId differs").containsOnly(bodies.get(0));

        for (int i = 0; i < 5; i++) {   // warm up every path
            timed("nobody" + i + "@example.test");
            timed("known@example.test");
            timed("removed@example.test");
        }
        long unknown = median(i -> timed("nobody" + i + "@example.test"));
        long wrong = median(i -> timed("known@example.test"));
        long removed = median(i -> timed("removed@example.test"));

        long spread = Math.max(unknown, Math.max(wrong, removed)) - Math.min(unknown, Math.min(wrong, removed));
        assertThat(spread).as("medians of 50: unknown %d ms, wrong password %d ms, removed %d ms", unknown, wrong,
                removed).isLessThanOrEqualTo(50);
    }

    // ── AC-3: the 5th wrong password → 429; then even the right one, for 15 minutes ──────────────────

    @Test
    @ApiTest("login")
    void ac3_theFifthWrongPasswordLocksFor15MinutesAndTheRightOneIsRefusedToo() {
        customer("mia@example.test", "ACTIVE");
        double before = logins("locked");

        for (int i = 0; i < 4; i++) {
            assertError(login("mia@example.test", "Wrong123", false), 401, "INVALID_CREDENTIALS", null);
        }
        Response locked = login("mia@example.test", "Wrong123", false);
        assertError(locked, 429, "ACCOUNT_LOCKED", null);
        assertThat(locked.jsonPath().getInt("error.details.retryAfterSec")).isEqualTo(900);
        assertThat(Integer.parseInt(locked.header("Retry-After"))).isEqualTo(900);

        Response right = login("mia@example.test", PASSWORD, false);
        assertError(right, 429, "ACCOUNT_LOCKED", null);
        assertThat(right.jsonPath().getInt("error.details.retryAfterSec")).isBetween(895, 900);
        assertThat(redis.keys("session:*")).isEmpty();
        assertThat(logins("locked")).isEqualTo(before + 2);

        redis.delete("lock:{mia@example.test}");   // 15 minutes later
        login("mia@example.test", PASSWORD, false).then().statusCode(200);
    }

    @Test
    @ApiTest("login")
    void anUnknownEmailIsLockedTheSameWay() {
        for (int i = 0; i < 4; i++) {
            assertError(login("nobody@example.test", "Wrong123", false), 401, "INVALID_CREDENTIALS", null);
        }
        assertError(login("nobody@example.test", "Wrong123", false), 429, "ACCOUNT_LOCKED", null);
    }

    // ── AC-4: 10 wrong passwords at the same moment → locked after exactly 5 ──────────────────────────

    @Test
    @ApiTest("login")
    void ac4_tenParallelWrongPasswordsLockAfterExactlyFiveCountedFailures() throws Exception {
        customer("mia@example.test", "ACTIVE");

        List<Integer> statuses = new ArrayList<>();
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(10)) {
            List<Future<Integer>> tries = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                tries.add(pool.submit(() -> {
                    start.await();
                    return login("mia@example.test", "Wrong123", false).statusCode();
                }));
            }
            start.countDown();
            for (Future<Integer> attempt : tries) {
                statuses.add(attempt.get());
            }
        }

        assertThat(statuses).filteredOn(s -> s == 401).hasSize(4);
        assertThat(statuses).filteredOn(s -> s == 429).hasSize(6);
        assertThat(redis.hasKey("lock:{mia@example.test}")).isTrue();
        assertThat(redis.hasKey("fail:{mia@example.test}")).isFalse();
    }

    // ── AC-5: 3 wrong, 1 right, 2 wrong → not locked ─────────────────────────────────────────────────

    @Test
    @ApiTest("login")
    void ac5_aLoginInBetweenStartsTheCountAgain() {
        customer("mia@example.test", "ACTIVE");
        for (int i = 0; i < 3; i++) {
            login("mia@example.test", "Wrong123", false).then().statusCode(401);
        }
        login("mia@example.test", PASSWORD, false).then().statusCode(200);
        for (int i = 0; i < 2; i++) {
            assertError(login("mia@example.test", "Wrong123", false), 401, "INVALID_CREDENTIALS", null);
        }

        assertThat(redis.hasKey("lock:{mia@example.test}")).isFalse();
        assertThat(redis.opsForValue().get("fail:{mia@example.test}")).isEqualTo("2");
        login("mia@example.test", PASSWORD, false).then().statusCode(200);
    }

    // ── AC-6: suspended → 403 only with the right password ──────────────────────────────────────────

    @Test
    @ApiTest("login")
    void ac6_aSuspendedCustomerGets403WithTheRightPasswordAnd401WithAWrongOne() {
        customer("mia@example.test", "SUSPENDED");

        assertError(login("mia@example.test", PASSWORD, false), 403, "ACCOUNT_SUSPENDED", null);
        assertThat(redis.hasKey("fail:{mia@example.test}")).as("no failure counted").isFalse();
        assertError(login("mia@example.test", "Wrong123", false), 401, "INVALID_CREDENTIALS", null);
        assertThat(redis.keys("session:*")).isEmpty();
    }

    @Test
    @ApiTest("login")
    void anInvitedAccountWithoutAPasswordLooksLikeAWrongPassword() {
        UUID id = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, vendor_name) "
                + "VALUES (?, 'VENDOR', 'INVITED', 'new@example.test', 'New Films')", id);

        assertError(login("new@example.test", PASSWORD, false), 401, "INVALID_CREDENTIALS", null);
        assertThat(redis.opsForValue().get("fail:{new@example.test}")).isEqualTo("1");
    }

    // ── AC-7: a vendor with Remember me → the 30-minute rule; homes by role ─────────────────────────

    @Test
    @ApiTest("login")
    void ac7_aVendorWithRememberMeGetsThe30MinuteRuleAndTheContentRightsPageFirst() {
        vendor("films@example.test", null);

        Response reply = login("films@example.test", PASSWORD, true);

        reply.then().statusCode(200);
        AUTH_TOKENS.assertValid(reply.asString());
        assertThat(reply.jsonPath().getLong("refreshTokenExpiresInSec")).isEqualTo(1800);
        assertThat(redis.getExpire(onlySession())).isBetween(1790L, 1800L);
        assertThat(reply.jsonPath().getString("home")).isEqualTo("CONTENT_RIGHTS");
        assertThat(reply.jsonPath().getString("user.vendorName")).isEqualTo("Kim Films");
        assertThat(reply.jsonPath().getString("user.role")).isEqualTo("VENDOR");
    }

    @Test
    @ApiTest("login")
    void aVendorWhoAcceptedTheRightsGoesToTheVendorDashboard() {
        vendor("films@example.test", Instant.parse("2026-12-01T10:00:00Z"));
        assertThat(login("films@example.test", PASSWORD, false).then().statusCode(200).extract().jsonPath()
                .getString("home")).isEqualTo("VENDOR_DASHBOARD");
    }

    @Test
    @ApiTest("login")
    void aSuperAdminLoginEndsTheOlderSuperAdminSession_FRLI07() {
        UUID id = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, password_hash) "
                + "VALUES (?, 'SUPER_ADMIN', 'ACTIVE', 'admin@example.test', ?)", id, hash);

        Response first = login("admin@example.test", PASSWORD, true);
        Response second = login("admin@example.test", PASSWORD, true);

        assertThat(first.then().statusCode(200).extract().jsonPath().getString("home")).isEqualTo("ADMIN_HOME");
        assertThat(second.then().statusCode(200).extract().jsonPath().getLong("refreshTokenExpiresInSec"))
                .as("no Remember me for admins").isEqualTo(1800);
        assertThat(redis.keys("session:*")).hasSize(1);
        assertThat(refresh(first.jsonPath().getString("refreshToken")).statusCode()).isEqualTo(401);
        assertThat(refresh(second.jsonPath().getString("refreshToken")).statusCode()).isEqualTo(200);
    }

    // ── AC-8: a pending password reset → its code stops working ─────────────────────────────────────

    @Test
    @ApiTest("login")
    void ac8_aLoginEndsAPendingPasswordReset() {
        customer("mia@example.test", "ACTIVE");
        String resetId = Ids.newId().toString();
        redis.opsForHash().putAll("reset:{mia@example.test}", Map.of("resetId", resetId, "codeHash", "h"));
        redis.opsForValue().set("reset_id:{" + resetId + "}", "mia@example.test");

        login("mia@example.test", PASSWORD, false).then().statusCode(200);

        assertThat(redis.hasKey("reset:{mia@example.test}")).isFalse();
        assertThat(redis.hasKey("reset_id:{" + resetId + "}")).isFalse();
    }

    // ── the Argon2 cost changed → the hash is made again ────────────────────────────────────────────

    @Test
    @ApiTest("login")
    void aHashOfAnOlderCostIsMadeAgainWithTheCurrentOneAfterALogin() {
        PasswordHasher older = new PasswordHasher(TestSignupSettings.with(
                new AccountSignupProperties.Password(8, 128, new AccountSignupProperties.Argon2(8192, 1, 1)), 50,
                "^[a-z]+$", TestSignupSettings.CODE));
        UUID id = customer("mia@example.test", "ACTIVE");
        sql.update("UPDATE users SET password_hash = ?, version = version + 1 WHERE id = ?", older.hash(PASSWORD),
                id);

        login("mia@example.test", PASSWORD, false).then().statusCode(200);

        String now = sql.queryForObject("SELECT password_hash FROM users WHERE id = ?", String.class, id);
        assertThat(now).startsWith("$argon2id$v=19$m=19456,t=2,p=1$");
        assertThat(passwords.matches(PASSWORD, now)).isTrue();
        login("mia@example.test", PASSWORD, false).then().statusCode(200);
        assertThat(sql.queryForObject("SELECT password_hash FROM users WHERE id = ?", String.class, id))
                .as("not made again when the cost is current").isEqualTo(now);
    }

    // ── each other status of the operation ──────────────────────────────────────────────────────────

    @Test
    @ApiTest("login")
    void badFieldsAre400FieldInvalidAndCountNoFailure() {
        assertError(login("not-an-email", PASSWORD, false), 400, "FIELD_INVALID", "email");
        assertError(login(null, PASSWORD, false), 400, "FIELD_INVALID", "email");
        assertError(login("a".repeat(250) + "@x.io", PASSWORD, false), 400, "FIELD_INVALID", "email");
        assertError(login("mia@example.test", null, false), 400, "FIELD_INVALID", "password");
        assertError(login("mia@example.test", "", false), 400, "FIELD_INVALID", "password");
        assertError(login("mia@example.test", "x".repeat(129), false), 400, "FIELD_INVALID", "password");
        assertThat(redis.keys("fail:*")).isEmpty();
    }

    @Test
    @ApiTest("login")
    void aPasswordOf128CharactersIsChecked() {
        assertError(login("mia@example.test", "x".repeat(128), false), 401, "INVALID_CREDENTIALS", null);
    }

    @Test
    @ApiTest("login")
    void redisDownIs503AndNobodyIsLoggedIn() {
        customer("mia@example.test", "ACTIVE");

        Response reply;
        DockerClientFactory.instance().client().pauseContainerCmd(redisContainer.getContainerId()).exec();
        try {
            reply = login("mia@example.test", PASSWORD, false);
        } finally {
            DockerClientFactory.instance().client().unpauseContainerCmd(redisContainer.getContainerId()).exec();
        }
        assertError(reply, 503, "SERVICE_UNAVAILABLE", null);
    }

    // ── never in logs ───────────────────────────────────────────────────────────────────────────────

    @Test
    void noPasswordOrEmailIsLogged_theLockCarriesTheEmailHash(CapturedOutput output) {
        customer("mia@example.test", "ACTIVE");
        login("mia@example.test", PASSWORD, false).then().statusCode(200);
        for (int i = 0; i < 5; i++) {
            login("mia@example.test", "Wrong123", false);
        }

        assertThat(output.getAll()).contains("login.ok").contains("login.locked")
                .contains(LoginStore.emailHash("mia@example.test")).doesNotContain("mia@example.test")
                .doesNotContain(PASSWORD).doesNotContain("Wrong123").doesNotContain(hash);
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    private Response login(String email, String password, Boolean rememberMe) {
        Map<String, Object> body = new HashMap<>();
        body.put("email", email);
        body.put("password", password);
        if (rememberMe != null) {
            body.put("rememberMe", rememberMe);
        }
        return given().port(port).contentType("application/json").body(body).post("/v1/auth/login");
    }

    private Response refresh(String refreshToken) {
        return given().port(port).contentType("application/json")
                .body(Map.of("refreshToken", refreshToken, "active", true)).post("/v1/auth/refresh");
    }

    /** One failed login's time in ms; the count of failures is cleared so no lock gets in the way. */
    private long timed(String email) {
        long start = System.nanoTime();
        int status = login(email, "Wrong123", false).statusCode();
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertThat(status).isEqualTo(401);
        redis.delete(redis.keys("fail:*"));
        return ms;
    }

    /** The median of 50 runs (decision D19 a): one slow run on a busy machine can't move it. */
    private static long median(IntToLongFunction run) {
        long[] ms = new long[50];
        for (int i = 0; i < ms.length; i++) {
            ms[i] = run.applyAsLong(i);
        }
        Arrays.sort(ms);
        return ms[ms.length / 2];
    }

    private double logins(String result) {
        return meters.counter(LoginService.METRIC, "result", result).count();
    }

    private UUID customer(String email, String status) {
        UUID id = Ids.newId();
        String name = email.substring(0, email.indexOf('@')).toLowerCase(Locale.ROOT);
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name, password_hash) "
                + "VALUES (?, 'CUSTOMER', ?, ?, ?, 'Mia', 'Kim', ?)", id, status, email,
                name.equals("mia") ? "mia_k" : name + "_u", hash);
        return id;
    }

    private void vendor(String email, Instant rightsAcceptedAt) {
        sql.update("INSERT INTO users (id, role, status, email, vendor_name, password_hash, rights_accepted_at) "
                + "VALUES (?, 'VENDOR', 'ACTIVE', ?, 'Kim Films', ?, ?)", Ids.newId(), email, hash,
                rightsAcceptedAt == null ? null : Timestamp.from(rightsAcceptedAt));
    }

    private static String onlySession() {
        assertThat(redis.keys("session:*")).hasSize(1);
        return redis.keys("session:*").iterator().next();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> claims(String jwt) throws Exception {
        String payload = jwt.split("\\.")[1];
        return JSON.readValue(new String(Base64.getUrlDecoder().decode(payload), StandardCharsets.UTF_8), Map.class);
    }

    private static void assertError(Response reply, int status, String code, String field) {
        String body = reply.then().statusCode(status).extract().asString();
        ErrorSchema.assertValid(body);
        assertThat(reply.jsonPath().getString("error.code")).isEqualTo(code);
        assertThat(reply.jsonPath().getString("error.field")).isEqualTo(field);
    }
}
