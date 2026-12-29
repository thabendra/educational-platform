package com.sparta.account.signup;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.util.ArrayList;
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

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sparta.account.ContractSchema;
import com.sparta.account.jwt.TestKeys;
import com.sparta.contracts.test.EventContract;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.testing.ApiTest;
import com.sparta.platform.testing.ErrorSchema;

import io.micrometer.core.instrument.MeterRegistry;
import io.restassured.response.Response;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ses.SesClient;

/**
 * POST /v1/signups/{signupId}/verify on a whole Account with PostgreSQL, Redis and LocalStack SES (ACC-04 AC-1 to
 * AC-6 and AC-8, the contract test, one test per status, nothing secret in the logs). Each test starts its sign-up
 * through POST /v1/signups and reads its code back from LocalStack. The outbox relay is off in the tests, so
 * account.created is read from the outbox table, as the Envelope the relay builds from it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class VerifyApiTest {

    static final String FROM = "no-reply@sparta.test";
    static final ObjectMapper JSON = new ObjectMapper();
    static final ContractSchema AUTH_TOKENS = ContractSchema.ofCommon("AuthTokens");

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

    @Autowired
    JdbcTemplate sql;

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
    }

    // ── AC-1: the right code → 201, a CUSTOMER, account.created without the email, the sign-up gone ───────

    @Test
    @ApiTest("verifySignup")
    @ApiTest("account.created")
    void ac1_theRightCodeIs201WithTokensACustomerAndAccountCreatedWithoutTheEmail() throws Exception {
        String email = unique("Ac1");
        UUID id = start(email, "Ac1_User");
        double before = verified("ok");

        Response reply = verify(id.toString(), lastCode(email));

        String body = reply.then().statusCode(201).header("Cache-Control", "no-store").extract().asString();
        AUTH_TOKENS.assertValid(body);
        Map<String, Object> user = sql.queryForMap("SELECT * FROM users");
        UUID userId = (UUID) user.get("id");
        assertThat(userId.version()).as("a UUIDv7").isEqualTo(7);
        assertThat(user).containsEntry("role", "CUSTOMER").containsEntry("status", "ACTIVE")
                .containsEntry("email", email).containsEntry("username", "Ac1_User")
                .containsEntry("first_name", "Ann").containsEntry("last_name", "Lee").containsEntry("version", 0L);
        assertThat((String) user.get("password_hash")).startsWith("$argon2id$");

        assertThat(reply.jsonPath().getString("user.id")).isEqualTo(userId.toString());
        assertThat(reply.jsonPath().getString("user.role")).isEqualTo("CUSTOMER");
        assertThat(reply.jsonPath().getString("user.username")).isEqualTo("Ac1_User");
        assertThat(reply.jsonPath().getString("home")).isEqualTo("CUSTOMER_DASHBOARD");
        assertThat(body).doesNotContain(email).doesNotContain("argon2");
        assertThat(reply.jsonPath().getLong("accessTokenExpiresInSec")).isEqualTo(60);
        assertThat(reply.jsonPath().getLong("refreshTokenExpiresInSec")).as("no Remember me").isEqualTo(1800);
        assertThat(claims(reply.jsonPath().getString("accessToken"))).containsEntry("sub", userId.toString())
                .containsEntry("role", "CUSTOMER");
        assertThat(refresh(reply.jsonPath().getString("refreshToken")).statusCode())
                .as("the session works").isEqualTo(200);

        Map<String, Object> event = sql.queryForMap("SELECT * FROM outbox");
        assertThat(event).containsEntry("destination", "topic:sparta-account-events")
                .containsEntry("type", "account.created").containsEntry("schema_version", 1)
                .containsEntry("aggregate_id", userId).containsEntry("aggregate_version", 0L);
        String payload = event.get("payload").toString();
        assertThat(payload).doesNotContain(email).doesNotContain("argon2");
        EventContract.assertValid("account.created", envelope(event));
        assertThat(JSON.readTree(payload).path("vendorName").isNull()).isTrue();

        assertThat(redis.hasKey(key(id))).isFalse();
        assertThat(redis.hasKey("signup_email:{" + email.toLowerCase(Locale.ROOT) + "}")).isFalse();
        assertThat(redis.hasKey("username:{ac1_user}")).isFalse();
        assertThat(verified("ok")).isEqualTo(before + 1);
    }

    @Test
    @ApiTest("verifySignup")
    void theSameCodeAgainAfterSuccessIs404AndNoSecondAccount() throws Exception {
        String email = unique("again");
        UUID id = start(email, "again_user");
        String code = lastCode(email);
        verify(id.toString(), code).then().statusCode(201);

        assertError(verify(id.toString(), code), 404, "SIGNUP_NOT_FOUND", null);
        assertThat(sql.queryForObject("SELECT count(*) FROM users", Long.class)).isEqualTo(1);
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox", Long.class)).isEqualTo(1);
    }

    // ── AC-2: 5 wrong codes → triesLeft 0, then the right one is CODE_EXPIRED ─────────────────────────

    @Test
    @ApiTest("verifySignup")
    void ac2_theFifthWrongCodeHasTriesLeft0AndThenTheRightOneIsExpired() throws Exception {
        String email = unique("ac2");
        UUID id = start(email, "ac2_user");
        String code = lastCode(email);

        for (int left = 4; left >= 0; left--) {
            Response reply = verify(id.toString(), wrong(code, left));
            assertError(reply, 400, "CODE_INVALID", "code");
            assertThat(reply.jsonPath().getInt("error.details.triesLeft")).isEqualTo(left);
        }
        assertError(verify(id.toString(), code), 400, "CODE_EXPIRED", "code");
        assertThat(sql.queryForObject("SELECT count(*) FROM users", Long.class)).isZero();
    }

    // ── AC-3: 10 parallel wrong guesses → exactly 5 counted ───────────────────────────────────────────

    @Test
    @ApiTest("verifySignup")
    void ac3_tenParallelWrongGuessesCountExactlyFive() throws Exception {
        String email = unique("ac3");
        UUID id = start(email, "ac3_user");
        String code = lastCode(email);

        List<String> codes = new ArrayList<>();
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(10)) {
            List<Future<String>> guesses = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                String guess = wrong(code, i);
                guesses.add(pool.submit(() -> {
                    start.await();
                    return verify(id.toString(), guess).then().statusCode(400).extract()
                            .jsonPath().getString("error.code");
                }));
            }
            start.countDown();
            for (Future<String> guess : guesses) {
                codes.add(guess.get());
            }
        }

        assertThat(codes).filteredOn("CODE_INVALID"::equals).hasSize(5);
        assertThat(codes).filteredOn("CODE_EXPIRED"::equals).hasSize(5);
        assertThat(redis.opsForHash().get(key(id), "tries")).isEqualTo("5");
        assertError(verify(id.toString(), code), 400, "CODE_EXPIRED", "code");
    }

    // ── AC-4: a code older than 10 minutes → CODE_EXPIRED ─────────────────────────────────────────────

    @Test
    @ApiTest("verifySignup")
    void ac4_aCodeOlderThanTenMinutesIsExpired() throws Exception {
        String email = unique("ac4");
        UUID id = start(email, "ac4_user");
        redis.opsForHash().put(key(id), "codeExpiresAt", String.valueOf(System.currentTimeMillis() - 1));

        assertError(verify(id.toString(), lastCode(email)), 400, "CODE_EXPIRED", "code");
        assertThat(redis.opsForHash().get(key(id), "tries")).as("no try used").isEqualTo("0");
    }

    // ── AC-5: a newer sign-up for the same email → 410 ────────────────────────────────────────────────

    @Test
    @ApiTest("verifySignup")
    void ac5_theOldSignupOfAnEmailWithANewerOneIs410() throws Exception {
        String email = unique("ac5");
        UUID older = start(email, "older_name");
        String olderCode = lastCode(email);
        redis.delete("code_cooldown:{" + email + "}");
        UUID newer = start(email, "newer_name");

        assertError(verify(older.toString(), olderCode), 410, "SIGNUP_REPLACED", null);
        verify(newer.toString(), lastCode(email)).then().statusCode(201);
        assertThat(sql.queryForObject("SELECT username FROM users", String.class)).isEqualTo("newer_name");
    }

    // ── AC-6: the email (or username) registered meanwhile → 409, the sign-up gone ───────────────────

    @Test
    @ApiTest("verifySignup")
    void ac6_anEmailRegisteredMeanwhileIs409AndThePendingKeysAreGone() throws Exception {
        String email = unique("ac6");
        UUID id = start(email, "ac6_user");
        account(email.toUpperCase(Locale.ROOT), "someone_else");   // registered after the code, in other capitals
        double before = verified("taken");

        assertError(verify(id.toString(), lastCode(email)), 409, "EMAIL_ALREADY_REGISTERED", null);

        assertThat(sql.queryForObject("SELECT count(*) FROM users", Long.class)).isEqualTo(1);
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox", Long.class)).as("rolled back").isZero();
        assertThat(redis.hasKey(key(id))).isFalse();
        assertThat(redis.hasKey("signup_email:{" + email + "}")).isFalse();
        assertThat(redis.hasKey("username:{ac6_user}")).isFalse();
        assertThat(verified("taken")).isEqualTo(before + 1);
    }

    @Test
    @ApiTest("verifySignup")
    void aUsernameRegisteredMeanwhileIs409UsernameTaken() throws Exception {
        String email = unique("taken");
        UUID id = start(email, "taken_user");
        account("someone@example.test", "TAKEN_user");

        assertError(verify(id.toString(), lastCode(email)), 409, "USERNAME_TAKEN", null);
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox", Long.class)).isZero();
        assertThat(redis.hasKey(key(id))).isFalse();
    }

    // ── AC-8: a sign-up older than 24 h → 404 ────────────────────────────────────────────────────────

    @Test
    @ApiTest("verifySignup")
    void ac8_aSignupOlderThan24HoursIs404() throws Exception {
        String email = unique("ac8");
        UUID id = start(email, "ac8_user");
        String code = lastCode(email);
        redis.delete(key(id));   // what Redis does when its 24 h TTL is over

        assertError(verify(id.toString(), code), 404, "SIGNUP_NOT_FOUND", null);
    }

    // ── each other status of the operation ──────────────────────────────────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = {"12345", "1234567", "12345a", "ABCDEF", "123 456", "１２３４５６", ""})
    @ApiTest("verifySignup")
    void aCodeThatIsNotSixDigitsIsFieldInvalidAndUsesNoTry(String code) throws Exception {
        String email = unique("form");
        UUID id = start(email, "form_user");

        assertError(verify(id.toString(), code), 400, "FIELD_INVALID", "code");
        assertThat(redis.opsForHash().get(key(id), "tries")).isEqualTo("0");
    }

    /** The JSON reader trims every text (CON-04), so a pasted code with spaces around it works (Code6: "pasting"). */
    @Test
    @ApiTest("verifySignup")
    void aPastedCodeWithSpacesAroundItWorks() throws Exception {
        String email = unique("paste");
        UUID id = start(email, "paste_user");

        verify(id.toString(), "  " + lastCode(email) + "\t").then().statusCode(201);
    }

    @Test
    @ApiTest("verifySignup")
    void aMissingCodeIsFieldInvalid() {
        Response reply = given().port(port).contentType("application/json").body("{}")
                .post("/v1/signups/" + Ids.newId() + "/verify");
        assertError(reply, 400, "FIELD_INVALID", "code");
    }

    @Test
    @ApiTest("verifySignup")
    void anUnknownSignupOrOneThatIsNotAUuidIs404() {
        assertError(verify(Ids.newId().toString(), "123456"), 404, "SIGNUP_NOT_FOUND", null);
        assertError(verify("not-a-signup", "123456"), 404, "SIGNUP_NOT_FOUND", null);
    }

    @Test
    void redisDownIs503AndNothingIsCreated() throws Exception {
        String email = unique("down");
        UUID id = start(email, "down_user");
        String code = lastCode(email);

        Response reply;
        pause(redisContainer);
        try {
            reply = verify(id.toString(), code);
        } finally {
            unpause(redisContainer);
        }
        assertError(reply, 503, "SERVICE_UNAVAILABLE", null);
        assertThat(sql.queryForObject("SELECT count(*) FROM users", Long.class)).isZero();
    }

    // ── never in logs ───────────────────────────────────────────────────────────────────────────────

    @Test
    void noCodeEmailOrPasswordHashIsLogged(CapturedOutput output) throws Exception {
        String email = unique("logs");
        UUID id = start(email, "logs_user");
        String code = lastCode(email);
        assertError(verify(id.toString(), wrong(code, 1)), 400, "CODE_INVALID", "code");
        verify(id.toString(), code).then().statusCode(201);
        String hash = sql.queryForObject("SELECT password_hash FROM users", String.class);

        assertThat(output.getAll()).contains("signup.verified").doesNotContain(email).doesNotContain(code)
                .doesNotContain(wrong(code, 1)).doesNotContain(hash);
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    /** Starts a sign-up through ACC-03's endpoint; its code goes out. */
    private UUID start(String email, String username) {
        Response reply = given().port(port).contentType("application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .body(Map.of("firstName", "Ann", "lastName", "Lee", "username", username, "email", email,
                        "password", "Secret12", "passwordConfirm", "Secret12"))
                .post("/v1/signups");
        return UUID.fromString(reply.then().statusCode(202).extract().jsonPath().getString("signupId"));
    }

    private Response verify(String signupId, String code) {
        return given().port(port).contentType("application/json").body(Map.of("code", code))
                .post("/v1/signups/" + signupId + "/verify");
    }

    private Response refresh(String refreshToken) {
        return given().port(port).contentType("application/json")
                .body(Map.of("refreshToken", refreshToken, "active", true)).post("/v1/auth/refresh");
    }

    /** A 6-digit code other than the right one, different for each n. */
    private static String wrong(String code, int n) {
        String guess = String.format("%06d", (Integer.parseInt(code) + 1 + n) % 1_000_000);
        return guess.equals(code) ? String.format("%06d", (Integer.parseInt(code) + 11) % 1_000_000) : guess;
    }

    private double verified(String result) {
        return meters.counter(VerifyService.METRIC, "result", result).count();
    }

    /** The Envelope the relay sends for an outbox row (libs/platform-outbox, OutboxMessages). */
    private static String envelope(Map<String, Object> row) throws Exception {
        Map<String, Object> envelope = new HashMap<>();
        envelope.put("eventId", row.get("id").toString());
        envelope.put("type", row.get("type"));
        envelope.put("schemaVersion", row.get("schema_version"));
        envelope.put("occurredAt", ((Timestamp) row.get("occurred_at")).toInstant().toString());
        envelope.put("aggregateId", row.get("aggregate_id").toString());
        envelope.put("aggregateVersion", row.get("aggregate_version"));
        envelope.put("requestId", row.get("request_id") == null ? null : row.get("request_id").toString());
        ObjectNode json = JSON.valueToTree(envelope);
        json.set("payload", JSON.readTree(row.get("payload").toString()));
        return JSON.writeValueAsString(json);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> claims(String jwt) throws Exception {
        String payload = jwt.split("\\.")[1];
        return JSON.readValue(new String(Base64.getUrlDecoder().decode(payload), StandardCharsets.UTF_8), Map.class);
    }

    private static String key(UUID id) {
        return "signup:{" + id + "}";
    }

    private static void assertError(Response reply, int status, String code, String field) {
        String body = reply.then().statusCode(status).extract().asString();
        ErrorSchema.assertValid(body);
        assertThat(reply.jsonPath().getString("error.code")).isEqualTo(code);
        assertThat(reply.jsonPath().getString("error.field")).isEqualTo(field);
    }

    /** An address no other test uses. */
    private static String unique(String test) {
        return "v" + test + "." + Ids.newId().toString().substring(24) + "@example.test";
    }

    private void account(String email, String username) {
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name) "
                + "VALUES (?, 'CUSTOMER', 'ACTIVE', ?, ?, 'Old', 'Owner')", Ids.newId(), email, username);
    }

    /** The code in the newest email to an address. */
    private static String lastCode(String to) throws Exception {
        List<JsonNode> sent = sentTo(to);
        String text = sent.get(sent.size() - 1).path("Body").path("text_part").asText();
        return text.replaceAll("(?s).*code is ([0-9]{6})\\..*", "$1");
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

    private static void pause(GenericContainer<?> container) {
        DockerClientFactory.instance().client().pauseContainerCmd(container.getContainerId()).exec();
    }

    private static void unpause(GenericContainer<?> container) {
        DockerClientFactory.instance().client().unpauseContainerCmd(container.getContainerId()).exec();
    }
}
