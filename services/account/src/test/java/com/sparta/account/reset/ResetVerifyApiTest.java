package com.sparta.account.reset;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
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
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sparta.account.ContractSchema;
import com.sparta.account.jwt.TestKeys;
import com.sparta.account.password.PasswordHasher;
import com.sparta.account.session.RefreshTokens;
import com.sparta.account.signup.TestRedis;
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
 * POST /v1/password-resets/{resetId}/verify on a whole Account with PostgreSQL, Redis and LocalStack SES (ACC-09 AC-1
 * to AC-6, the contract test, every status, Redis down, nothing secret in the logs). Each test starts its reset
 * through POST /v1/password-resets (ACC-08) and reads its code back from LocalStack. Setting the new password (ACC-10)
 * is not built yet: the token is checked where ACC-10 will find it, reset_tok:{SHA-256 of the token}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class ResetVerifyApiTest {

    static final String FROM = "no-reply@sparta.test";
    static final String PASSWORD = "Secret12";
    static final ObjectMapper JSON = new ObjectMapper();
    static final ContractSchema RESET_TOKEN = ContractSchema.of("ResetToken");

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
    PasswordHasher passwords;

    @Autowired
    MeterRegistry meters;

    @BeforeEach
    void empty() {
        redis.execute(connection -> {
            connection.serverCommands().flushAll();
            return null;
        }, true);
        sql.update("DELETE FROM users");
    }

    // ── AC-1: the right code → 200 with a reset token valid 600 s ───────────────────────────────────

    @Test
    @ApiTest("verifyPasswordReset")
    void ac1_theRightCodeGivesAResetTokenValid600Seconds() throws Exception {
        String email = unique("ac1");
        UUID userId = account(email);
        UUID resetId = startReset(email);

        Response reply = verify(resetId.toString(), lastCode(email));

        String body = reply.then().statusCode(200).header("Cache-Control", "no-store").extract().asString();
        RESET_TOKEN.assertValid(body);
        String token = reply.jsonPath().getString("resetToken");
        assertThat(token).matches("[A-Za-z0-9_-]{43}");
        assertThat(reply.jsonPath().getInt("resetTokenExpiresInSec")).isEqualTo(600);
        String tokenKey = "reset_tok:{" + RefreshTokens.hash(token) + "}";
        assertThat(redis.opsForHash().entries(tokenKey))
                .isEqualTo(Map.of("userId", userId.toString(), "resetId", resetId.toString()));
        assertThat(redis.getExpire(tokenKey)).isBetween(590L, 600L);
        assertThat(redis.keys("reset_tok:*")).hasSize(1);   // only the hash is stored, never the token
        assertThat(redis.keys("*" + token + "*")).isEmpty();
    }

    // ── AC-2: the same code from a second device → 409 CODE_ALREADY_USED ─────────────────────────────

    @Test
    @ApiTest("verifyPasswordReset")
    void ac2_theSameCodeAgainIs409CodeAlreadyUsed() throws Exception {
        String email = unique("ac2");
        account(email);
        UUID resetId = startReset(email);
        String code = lastCode(email);
        verify(resetId.toString(), code).then().statusCode(200);

        assertError(verify(resetId.toString(), code), 409, "CODE_ALREADY_USED");
        assertThat(redis.keys("reset_tok:*")).hasSize(1);
    }

    // ── AC-3: 5 wrong codes, then the right one → CODE_EXPIRED ──────────────────────────────────────

    @Test
    @ApiTest("verifyPasswordReset")
    void ac3_fiveWrongCodesThenTheRightOneIsCodeExpired() throws Exception {
        String email = unique("ac3");
        account(email);
        UUID resetId = startReset(email);
        String code = lastCode(email);

        List<String> wrongReplies = wrongTries(resetId, code);

        assertThat(wrongReplies).containsExactly("CODE_INVALID:4", "CODE_INVALID:3", "CODE_INVALID:2",
                "CODE_INVALID:1", "CODE_INVALID:0");
        Response reply = verify(resetId.toString(), code);
        assertError(reply, 400, "CODE_EXPIRED");
        assertThat(reply.jsonPath().getString("error.field")).isEqualTo("code");
        assertThat(redis.keys("reset_tok:*")).isEmpty();
    }

    // ── AC-4: a replaced resetId → 410 CODE_REPLACED ────────────────────────────────────────────────

    @Test
    @ApiTest("verifyPasswordReset")
    void ac4_aReplacedResetIs410EvenWithItsOwnCode() throws Exception {
        String email = unique("ac4");
        account(email);
        UUID first = startReset(email);
        String firstCode = lastCode(email);
        later();
        startReset(email);
        waitFor(() -> sentTo(email).size() == 2);

        assertError(verify(first.toString(), firstCode), 410, "CODE_REPLACED");
    }

    // ── AC-5: a decoy → the same replies as a real reset ────────────────────────────────────────────

    @Test
    @ApiTest("verifyPasswordReset")
    void ac5_aDecoyGivesTheSameRepliesAsARealReset() throws Exception {
        String real = unique("ac5real");
        account(real);
        UUID realId = startReset(real);
        String realCode = lastCode(real);
        String decoy = unique("ac5decoy");
        UUID decoyId = resetIdOf(start(decoy));
        waitFor(() -> Boolean.TRUE.equals(redis.hasKey("reset:{" + decoy + "}")));

        List<String> forReal = wrongTries(realId, realCode);
        List<String> forDecoy = wrongTries(decoyId, realCode);

        assertThat(forDecoy).isEqualTo(forReal);
        Response afterReal = verify(realId.toString(), realCode);
        Response afterDecoy = verify(decoyId.toString(), realCode);
        assertError(afterReal, 400, "CODE_EXPIRED");
        assertError(afterDecoy, 400, "CODE_EXPIRED");
        assertThat(afterDecoy.jsonPath().getMap("error").keySet())
                .isEqualTo(afterReal.jsonPath().getMap("error").keySet());
        assertThat(sentTo(decoy)).isEmpty();
    }

    // ── AC-6: a normal login after the code was sent → 404 RESET_NOT_FOUND ──────────────────────────

    @Test
    @ApiTest("verifyPasswordReset")
    void ac6_aLoginAfterTheCodeWasSentEndsTheReset() throws Exception {
        String email = unique("ac6");
        account(email);
        UUID resetId = startReset(email);
        String code = lastCode(email);

        given().port(port).contentType("application/json")
                .body(Map.of("email", email, "password", PASSWORD, "rememberMe", false))
                .post("/v1/auth/login").then().statusCode(200);   // ACC-06's login_ok ends it (FR-FP-13)

        assertError(verify(resetId.toString(), code), 404, "RESET_NOT_FOUND");
    }

    // ── each status ──────────────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("verifyPasswordReset")
    void aCodeThatIsNotSixDigitsIs400FieldInvalidAndUsesNoTry() throws Exception {
        String email = unique("form");
        account(email);
        UUID resetId = startReset(email);

        List<Object> codes = new ArrayList<>(List.of("12345", "1234567", "12a456", ""));
        codes.add(null);
        for (Object code : codes) {
            Map<String, Object> body = new HashMap<>();
            body.put("code", code);
            Response reply = given().port(port).contentType("application/json").body(body)
                    .post("/v1/password-resets/" + resetId + "/verify");
            assertError(reply, 400, "FIELD_INVALID");
            assertThat(reply.jsonPath().getString("error.field")).isEqualTo("code");
        }
        assertThat(redis.opsForHash().get("reset:{" + email + "}", "tries")).isEqualTo("0");
        verify(resetId.toString(), lastCode(email)).then().statusCode(200);   // still works
    }

    @Test
    @ApiTest("verifyPasswordReset")
    void anUnknownResetOrOneThatIsNotAUuidIs404() {
        assertError(verify(Ids.newId().toString(), "123456"), 404, "RESET_NOT_FOUND");
        assertError(verify("not-a-reset", "123456"), 404, "RESET_NOT_FOUND");
    }

    @Test
    @ApiTest("verifyPasswordReset")
    void accountRedisDownIs503() {
        Response reply;
        pause(redisContainer);
        try {
            reply = verify(Ids.newId().toString(), "123456");
        } finally {
            unpause(redisContainer);
        }

        assertError(reply, 503, "SERVICE_UNAVAILABLE");
    }

    // ── metric and logs ──────────────────────────────────────────────────────────────────────────────

    @Test
    void theMetricCountsEachResult() throws Exception {
        double ok = count("ok");
        double wrong = count("wrong");
        String email = unique("metric");
        account(email);
        UUID resetId = startReset(email);
        String code = lastCode(email);

        verify(resetId.toString(), code.equals("000000") ? "111111" : "000000").then().statusCode(400);
        verify(resetId.toString(), code).then().statusCode(200);

        assertThat(count("wrong")).isEqualTo(wrong + 1);
        assertThat(count("ok")).isEqualTo(ok + 1);
    }

    @Test
    void noTokenOrEmailIsLogged(CapturedOutput output) throws Exception {
        String email = unique("logs");
        account(email);
        UUID resetId = startReset(email);
        String code = lastCode(email);

        String token = verify(resetId.toString(), code).then().statusCode(200).extract().jsonPath()
                .getString("resetToken");

        assertThat(output.getAll()).contains("reset.verified").contains(resetId.toString())
                .doesNotContain(token).doesNotContain(RefreshTokens.hash(token)).doesNotContain(email);
        // The 6-digit code isn't searched for: any 6 digits may turn up by chance in ids and times.
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────

    /** Five wrong codes, each reply as "CODE:triesLeft". */
    private List<String> wrongTries(UUID resetId, String rightCode) {
        List<String> replies = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            String wrong = String.format(Locale.ROOT, "%06d", (Integer.parseInt(rightCode) + 1 + i) % 1_000_000);
            Response reply = verify(resetId.toString(), wrong);
            assertError(reply, 400, "CODE_INVALID");
            replies.add(reply.jsonPath().getString("error.code") + ":"
                    + reply.jsonPath().getInt("error.details.triesLeft"));
        }
        return replies;
    }

    private Response verify(String resetId, String code) {
        return given().port(port).contentType("application/json").body(Map.of("code", code))
                .post("/v1/password-resets/" + resetId + "/verify");
    }

    private Response start(String email) {
        return given().port(port).contentType("application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString()).body(Map.of("email", email))
                .post("/v1/password-resets");
    }

    /** Starts a reset for an account and waits for its email. */
    private UUID startReset(String email) {
        int before = sentTo(email).size();
        UUID resetId = resetIdOf(start(email));
        waitFor(() -> sentTo(email).size() > before);
        return resetId;
    }

    private static UUID resetIdOf(Response reply) {
        return UUID.fromString(reply.then().statusCode(202).extract().jsonPath().getString("resetId"));
    }

    private double count(String result) {
        var counter = meters.find(ResetVerifyService.METRIC).tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    /** 60 s or more have passed since the last code of every email: the cooldowns are over. */
    private static void later() {
        List<String> cooldowns = new ArrayList<>(redis.keys("code_cooldown:*"));
        if (!cooldowns.isEmpty()) {
            redis.delete(cooldowns);
        }
    }

    private UUID account(String email) {
        UUID id = Ids.newId();
        String name = email.substring(0, email.indexOf('@')).replace('.', '_');
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name, password_hash) "
                + "VALUES (?, 'CUSTOMER', 'ACTIVE', ?, ?, 'Ann', 'Lee', ?)", id, email, name,
                passwords.hash(PASSWORD));
        return id;
    }

    private static void assertError(Response reply, int status, String code) {
        String body = reply.then().statusCode(status).extract().asString();
        ErrorSchema.assertValid(body);
        assertThat(reply.jsonPath().getString("error.code")).isEqualTo(code);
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

    /** The code in the newest email to an address. */
    private static String lastCode(String to) {
        List<JsonNode> sent = sentTo(to);
        String text = sent.get(sent.size() - 1).path("Body").path("text_part").asText();
        return text.replaceAll("(?s).*code is ([0-9]{6})\\..*", "$1");
    }

    /** The emails LocalStack's SES sent to an address (its /_aws/ses endpoint lists every one). */
    private static List<JsonNode> sentTo(String to) {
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
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted", e);
        } catch (Exception e) {
            throw new AssertionError("LocalStack's SES list", e);
        }
    }

    private static void pause(GenericContainer<?> container) {
        DockerClientFactory.instance().client().pauseContainerCmd(container.getContainerId()).exec();
    }

    private static void unpause(GenericContainer<?> container) {
        DockerClientFactory.instance().client().unpauseContainerCmd(container.getContainerId()).exec();
    }
}
