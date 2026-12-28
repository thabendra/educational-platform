package com.sparta.account.signup;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sparta.account.ContractSchema;
import com.sparta.account.jwt.TestKeys;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.testing.ApiTest;
import com.sparta.platform.testing.ErrorSchema;

import io.restassured.response.Response;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ses.SesClient;

/**
 * POST /v1/signups on a whole Account with PostgreSQL, Redis and LocalStack SES (ACC-03 AC-1 to AC-8, the contract
 * test, and one test per status code). Emails are read back from LocalStack; each test uses its own addresses.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
class SignupApiTest {

    static final String FROM = "no-reply@sparta.test";
    static final ObjectMapper JSON = new ObjectMapper();
    static final ContractSchema CODE_SENT = ContractSchema.of("CodeSent");

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redisContainer = TestRedis.create();

    @Container
    static LocalStackContainer aws = new LocalStackContainer(DockerImageName.parse("localstack/localstack:4.14.0"));

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        registry.add("sparta.account.jwt.key-set-file", TestKeys::keySetFile);
        registry.add("spring.cloud.aws.endpoint", () -> aws.getEndpoint().toString());
        registry.add("spring.cloud.aws.region.static", aws::getRegion);
    }

    @BeforeAll
    static void connectRedis() {
        redis = TestRedis.template(redisContainer);
    }

    @AfterAll
    static void disconnectRedis() {
        ((LettuceConnectionFactory) redis.getConnectionFactory()).destroy();
    }

    @BeforeAll
    static void verifySender() {   // PLT-02 does this on kind
        try (SesClient ses = SesClient.builder().endpointOverride(aws.getEndpoint()).region(Region.of(aws.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build()) {
            ses.verifyEmailIdentity(v -> v.emailAddress(FROM));
        }
    }

    @LocalServerPort
    int port;

    /** The test's own connection: the app's gives up after 200 ms (its setting), too short for a busy test machine. */
    static StringRedisTemplate redis;

    @Autowired
    JdbcTemplate sql;

    @BeforeEach
    void empty() {
        redis.execute(connection -> {
            connection.serverCommands().flushAll();
            return null;
        }, true);
        sql.update("DELETE FROM users");
    }

    // ── AC-1: 202, a signupId and exactly one email with a 6-digit code ──────

    @Test
    @ApiTest("startSignup")
    void ac1_aValidSignupIs202WithExactlyOneEmailWithASixDigitCode() throws Exception {
        String email = unique("ac1");

        Response reply = signup(email, "ac1_user", UUID.randomUUID());

        reply.then().statusCode(202).header("Cache-Control", "no-store");
        assertThat(reply.jsonPath().getString("signupId")).matches("[0-9a-f-]{36}");
        assertThat(reply.jsonPath().getString("emailMasked")).isEqualTo("a****@example.test");
        assertThat(reply.jsonPath().getInt("codeExpiresInSec")).isEqualTo(600);
        assertThat(reply.jsonPath().getInt("resendAfterSec")).isEqualTo(60);
        assertThat(reply.jsonPath().getInt("resendsLeft")).isEqualTo(5);
        List<JsonNode> sent = sentTo(email);
        assertThat(sent).hasSize(1);
        String text = sent.get(0).path("Body").path("text_part").asText();
        assertThat(text).containsPattern("code is [0-9]{6}\\.");
        String code = text.replaceAll("(?s).*code is ([0-9]{6})\\..*", "$1");
        UUID signupId = UUID.fromString(reply.jsonPath().getString("signupId"));
        assertThat(redis.opsForHash().get("signup:{" + signupId + "}", "codeHash"))
                .isEqualTo(SignupCodes.hash(signupId, code));   // the emailed code is the stored one
        assertThat(redis.opsForHash().get("signup:{" + signupId + "}", "passwordHash").toString())
                .startsWith("$argon2id$");
        assertThat(sql.queryForObject("SELECT count(*) FROM users", Integer.class)).isZero();   // nothing in the DB
    }

    @Test
    void theReplyMatchesTheContractsCodeSent() {   // contract test
        String body = signup(unique("contract"), "contract_1", UUID.randomUUID()).then().statusCode(202).extract()
                .asString();

        CODE_SENT.assertValid(body);
    }

    // ── AC-2, AC-3: 409 and no email ──────────────────────────────────────────

    @Test
    void ac2_aTakenUsernameInOtherCapitalsIs409AndNoEmail() throws Exception {
        account("someone@example.test", "john_1");
        String email = unique("ac2");

        Response reply = signup(email, "John_1", UUID.randomUUID());

        assertError(reply, 409, "USERNAME_TAKEN", "username");
        assertThat(sentTo(email)).isEmpty();
    }

    @Test
    void ac3_aRegisteredEmailIs409AndNoEmail() throws Exception {
        String email = unique("ac3");
        account(email.toUpperCase(java.util.Locale.ROOT), "first_owner");

        Response reply = signup(email, "new_name", UUID.randomUUID());

        assertError(reply, 409, "EMAIL_ALREADY_REGISTERED", "email");
        assertThat(sentTo(email)).isEmpty();
    }

    // ── AC-4: 400 FIELD_INVALID on password ───────────────────────────────────

    @Test
    void ac4_abc12345Is400OnPassword() throws Exception {
        String email = unique("ac4");

        Response reply = post(body(email, "ac4_user", "abc12345", "abc12345"), UUID.randomUUID());

        assertError(reply, 400, "FIELD_INVALID", "password");
        assertThat(sentTo(email)).isEmpty();
    }

    @Test
    void aDifferentConfirmationIs400PasswordMismatch() {
        assertError(post(body(unique("mm"), "mm_user", "Secret12", "Secret13"), UUID.randomUUID()), 400,
                "PASSWORD_MISMATCH", "passwordConfirm");
    }

    @Test
    void anUnknownFieldIsRefused() {   // additionalProperties: false; a role is never taken from the request
        Map<String, Object> body = new java.util.HashMap<>(body(unique("role"), "role_user", "Secret12", "Secret12"));
        body.put("role", "SUPER_ADMIN");

        assertError(post(body, UUID.randomUUID()), 400, "FIELD_INVALID", "role");
    }

    @Test
    void aMissingIdempotencyKeyIsRefused() {
        Response reply = given().port(port).contentType("application/json")
                .body(body(unique("nokey"), "nokey_user", "Secret12", "Secret12")).post("/v1/signups");

        assertError(reply, 400, "FIELD_INVALID", "Idempotency-Key");
    }

    // ── AC-5: SES down → 503, the hourly count unchanged ─────────────────────

    @Test
    void ac5_sesDownIs503AndTheHourlyCountIsUnchanged() throws Exception {
        String email = unique("ac5");
        signup(email, "ac5_first", UUID.randomUUID()).then().statusCode(202);
        redis.delete("code_cooldown:{" + email + "}");   // as if 60 s had passed
        assertThat(redis.opsForValue().get("code_count:{" + email + "}")).isEqualTo("1");

        Response reply;
        pause(aws);
        try {
            reply = signup(email, "ac5_second", UUID.randomUUID());
        } finally {
            unpause(aws);
        }

        assertError(reply, 503, "EMAIL_UNAVAILABLE", null);
        assertThat(redis.opsForValue().get("code_count:{" + email + "}")).isEqualTo("1");
        assertThat(redis.hasKey("username:{ac5_second}")).isFalse();   // the hold was let go
        // Not checked: whether the timed-out email arrives later. A paused LocalStack, like a slow SES, may still
        // deliver it; its sign-up is undone, so that code leads nowhere and the visitor simply tries again.
    }

    // ── AC-6: 429 RESEND_TOO_SOON with retryAfterSec about 30 ────────────────

    @Test
    void ac6_aSignupStarted30SecondsAgoMakesTheNextWaitAbout30Seconds() throws Exception {
        String email = unique("ac6");
        signup(email, "ac6_first", UUID.randomUUID()).then().statusCode(202);
        redis.expire("code_cooldown:{" + email + "}", Duration.ofSeconds(30));   // it started 30 s ago

        Response reply = signup(email, "ac6_second", UUID.randomUUID());

        assertError(reply, 429, "RESEND_TOO_SOON", null);
        assertThat(reply.jsonPath().getInt("error.details.retryAfterSec")).isBetween(28, 30);
        assertThat(Integer.parseInt(reply.header("Retry-After"))).isBetween(28, 30);
        assertThat(sentTo(email)).hasSize(1);
        assertThat(redis.hasKey("username:{ac6_second}")).isFalse();
    }

    @Test
    void theSixthCodeInAnHourIs429CodeLimit() {
        String email = unique("limit");
        for (int i = 1; i <= 5; i++) {
            signup(email, "limit_" + i, UUID.randomUUID()).then().statusCode(202);
            redis.delete("code_cooldown:{" + email + "}");
        }

        Response reply = signup(email, "limit_6", UUID.randomUUID());

        assertError(reply, 429, "CODE_LIMIT", null);
        assertThat(reply.jsonPath().getInt("error.details.retryAfterSec")).isBetween(3500, 3600);
    }

    // ── AC-7: the same Idempotency-Key twice → the same 202 twice, one email ─

    @Test
    void ac7_theSameKeyTwiceGivesTheSameReplyAndOneEmail() throws Exception {
        String email = unique("ac7");
        UUID key = UUID.randomUUID();

        String first = signup(email, "ac7_user", key).then().statusCode(202).extract().asString();
        String second = signup(email, "ac7_user", key).then().statusCode(202).extract().asString();

        assertThat(JSON.readTree(second)).isEqualTo(JSON.readTree(first));
        assertThat(sentTo(email)).hasSize(1);
    }

    @Test
    void theSameKeyWithOtherDetailsIs409() {
        UUID key = UUID.randomUUID();
        signup(unique("reuse"), "reuse_user", key).then().statusCode(202);

        assertError(signup(unique("reuse2"), "reuse_other", key), 409, "IDEMPOTENCY_KEY_REUSED", null);
    }

    // ── AC-8: two parallel requests with one new username → one 202, one 409 ─

    @Test
    void ac8_twoParallelRequestsForOneNewUsernameGiveOne202AndOne409() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 10; round++) {
                String username = "race_" + round;
                CountDownLatch start = new CountDownLatch(1);
                List<Future<Integer>> replies = new ArrayList<>();
                for (String who : List.of("a", "b")) {
                    String email = unique("race" + round + who);
                    replies.add(pool.submit(() -> {
                        start.await();
                        return signup(email, username, UUID.randomUUID()).statusCode();
                    }));
                }
                start.countDown();
                List<Integer> statuses = new ArrayList<>();
                for (Future<Integer> reply : replies) {
                    statuses.add(reply.get());
                }
                assertThat(statuses).as("round " + round).containsExactlyInAnyOrder(202, 409);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ── a dependency down ─────────────────────────────────────────────────────

    @Test
    void redisDownIs503ServiceUnavailable() {
        Response reply;
        pause(redisContainer);
        try {
            reply = signup(unique("redis"), "redis_user", UUID.randomUUID());
        } finally {
            unpause(redisContainer);
        }

        assertError(reply, 503, "SERVICE_UNAVAILABLE", null);
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private Response signup(String email, String username, UUID key) {
        return post(body(email, username, "Secret12", "Secret12"), key);
    }

    private Response post(Map<String, Object> body, UUID key) {
        return given().port(port).contentType("application/json").header("Idempotency-Key", key.toString())
                .body(body).post("/v1/signups");
    }

    private static Map<String, Object> body(String email, String username, String password, String confirm) {
        return Map.of("firstName", "Ann", "lastName", "Lee", "username", username, "email", email,
                "password", password, "passwordConfirm", confirm);
    }

    private static void assertError(Response reply, int status, String code, String field) {
        String body = reply.then().statusCode(status).extract().asString();
        ErrorSchema.assertValid(body);
        assertThat(reply.jsonPath().getString("error.code")).isEqualTo(code);
        if (field != null) {
            assertThat(reply.jsonPath().getString("error.field")).isEqualTo(field);
        }
    }

    /** An address no other test uses, starting with "a" (the mask in AC-1). */
    private static String unique(String test) {
        return "a" + test.toLowerCase(java.util.Locale.ROOT) + "." + Ids.newId().toString().substring(24)
                + "@example.test";
    }

    private void account(String email, String username) {
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name) "
                + "VALUES (?, 'CUSTOMER', 'ACTIVE', ?, ?, 'Old', 'Owner')", Ids.newId(), email, username);
    }

    /** The emails LocalStack's SES sent to an address (its /_aws/ses endpoint lists every one). */
    private static List<JsonNode> sentTo(String to) throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            String all = http.send(HttpRequest.newBuilder(aws.getEndpoint().resolve("/_aws/ses")).build(),
                    HttpResponse.BodyHandlers.ofString()).body();
            List<JsonNode> mine = new ArrayList<>();
            for (JsonNode message : JSON.readTree(all).path("messages")) {
                if (message.path("Destination").path("ToAddresses").toString().contains("\"" + to + "\"")) {
                    mine.add(message);
                }
            }
            return mine;
        }
    }

    /**
     * The platform's Redis timeouts on a real Redis: getting the connection may take 2 s (a cold JVM needs about one,
     * ACC-03 on kind), but each command still gives up after about 200 ms when Redis stops answering: 503, never a
     * long wait.
     */
    @Test
    void aRedisCommandStillGivesUpAfterAbout200Ms(@Autowired StringRedisTemplate appRedis) {
        appRedis.hasKey("warm-up");   // the connection exists, so only the command is timed
        pause(redisContainer);
        try {
            long start = System.nanoTime();
            assertThatThrownBy(() -> appRedis.hasKey("any")).isInstanceOf(QueryTimeoutException.class);
            long ms = Duration.ofNanos(System.nanoTime() - start).toMillis();
            assertThat(ms).as("the command timeout, not the 2 s connect timeout").isBetween(150L, 1500L);
        } finally {
            unpause(redisContainer);
        }
    }

    private static void pause(GenericContainer<?> container) {
        DockerClientFactory.instance().client().pauseContainerCmd(container.getContainerId()).exec();
    }

    private static void unpause(GenericContainer<?> container) {
        DockerClientFactory.instance().client().unpauseContainerCmd(container.getContainerId()).exec();
    }
}
