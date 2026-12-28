package com.sparta.account.signup;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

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
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.testing.ApiTest;
import com.sparta.platform.testing.ErrorSchema;

import io.restassured.response.Response;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ses.SesClient;

/**
 * POST /v1/signups/{signupId}/resend on a whole Account with PostgreSQL, Redis and LocalStack SES (ACC-05 AC-1 to
 * AC-6, the contract test, one test per status, nothing secret in the logs). Each test starts its sign-up through
 * POST /v1/signups and reads its codes back from LocalStack. Time passing is set on the Redis keys: the cooldown
 * deleted is "60 s later". Verify (ACC-04) is not built yet: "the old code stops working" is checked on the stored
 * hash, the one verify will compare with.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class ResendApiTest {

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

    @BeforeEach
    void empty() {
        redis.execute(connection -> {
            connection.serverCommands().flushAll();
            return null;
        }, true);
        sql.update("DELETE FROM users");
    }

    // ── AC-1: a code sent 70 s ago → 202, a new email, only the new code works ───────────────────────

    @Test
    @ApiTest("resendSignupCode")
    void ac1_aResend70SecondsLaterIs202WithANewEmailAndOnlyTheNewCodeWorks() throws Exception {
        String email = unique("ac1");
        UUID id = start(email, "ac1_user");
        String oldCode = lastCode(email);
        later();

        Response reply = resend(id.toString());

        String body = reply.then().statusCode(202).header("Cache-Control", "no-store").extract().asString();
        CODE_SENT.assertValid(body);
        assertThat(reply.jsonPath().getString("signupId")).isEqualTo(id.toString());
        assertThat(reply.jsonPath().getString("emailMasked")).isEqualTo("a****@example.test");
        assertThat(reply.jsonPath().getInt("codeExpiresInSec")).isEqualTo(600);
        assertThat(reply.jsonPath().getInt("resendAfterSec")).isEqualTo(60);
        assertThat(reply.jsonPath().getInt("resendsLeft")).isEqualTo(4);
        assertThat(sentTo(email)).hasSize(2);
        String newCode = lastCode(email);
        Object stored = redis.opsForHash().get(key(id), "codeHash");
        assertThat(stored).isEqualTo(SignupCodes.hash(id, newCode));
        if (!newCode.equals(oldCode)) {   // one time in a million both codes are the same 6 digits
            assertThat(stored).isNotEqualTo(SignupCodes.hash(id, oldCode));
        }
        assertThat(redis.opsForHash().get(key(id), "tries")).isEqualTo("0");
        assertThat(redis.getExpire("username:{ac1_user}")).isBetween(590L, 600L);
    }

    // ── AC-2: a code sent 20 s ago → 429 RESEND_TOO_SOON, about 40 s ─────────────────────────────────

    @Test
    @ApiTest("resendSignupCode")
    void ac2_aResend20SecondsLaterIs429ResendTooSoonWithAbout40Seconds() throws Exception {
        String email = unique("ac2");
        UUID id = start(email, "ac2_user");
        redis.expire(cooldown(email), Duration.ofSeconds(40));   // sent 20 s ago

        Response reply = resend(id.toString());

        assertError(reply, 429, "RESEND_TOO_SOON");
        assertThat(reply.jsonPath().getInt("error.details.retryAfterSec")).isBetween(38, 40);
        assertThat(Integer.parseInt(reply.header("Retry-After"))).isBetween(38, 40);
        assertThat(sentTo(email)).hasSize(1);
        assertThat(redis.opsForHash().get(key(id), "resends")).isEqualTo("0");
    }

    // ── AC-3: 5 codes this hour, sign-up and reset together → 429 CODE_LIMIT ────────────────────────

    @Test
    @ApiTest("resendSignupCode")
    void ac3_fiveCodesThisHourIs429CodeLimit() throws Exception {
        String email = unique("ac3");
        UUID id = start(email, "ac3_user");
        later();
        redis.opsForValue().set("code_count:{" + email + "}", "5", Duration.ofMinutes(50));   // 4 reset codes too

        Response reply = resend(id.toString());

        assertError(reply, 429, "CODE_LIMIT");
        assertThat(reply.jsonPath().getInt("error.details.retryAfterSec")).isBetween(2990, 3000);
        assertThat(sentTo(email)).hasSize(1);
    }

    // ── AC-4: the username taken meanwhile → 409 USERNAME_TAKEN ─────────────────────────────────────

    @Test
    @ApiTest("resendSignupCode")
    void ac4_aUsernameRegisteredBySomeoneElseMeanwhileIs409() throws Exception {
        String email = unique("ac4");
        UUID id = start(email, "ac4_user");
        later();
        account("someone@example.test", "AC4_User");   // registered after the first code, in other capitals

        assertError(resend(id.toString()), 409, "USERNAME_TAKEN");
        assertThat(sentTo(email)).hasSize(1);
    }

    @Test
    @ApiTest("resendSignupCode")
    void aUsernameHeldByAnotherSignupAfterTheHoldRanOutIs409() throws Exception {
        String email = unique("held");
        UUID id = start(email, "held_user");
        later();
        redis.delete("username:{held_user}");   // 10 minutes passed
        start(unique("other"), "held_user");    // someone else holds it now

        assertError(resend(id.toString()), 409, "USERNAME_TAKEN");
        assertThat(sentTo(email)).hasSize(1);
    }

    // ── AC-5: SES down → 503, the cooldown and counts unchanged ────────────────────────────────────

    @Test
    @ApiTest("resendSignupCode")
    void ac5_sesDownIs503AndTheCooldownAndCountsAreUnchanged() throws Exception {
        String email = unique("ac5");
        UUID id = start(email, "ac5_user");
        later();

        Response reply;
        pause(aws);
        try {
            reply = resend(id.toString());
        } finally {
            unpause(aws);
        }

        assertError(reply, 503, "EMAIL_UNAVAILABLE");
        assertThat(redis.hasKey(cooldown(email))).isFalse();
        assertThat(redis.opsForValue().get("code_count:{" + email + "}")).isEqualTo("1");
        assertThat(redis.opsForHash().get(key(id), "resends")).isEqualTo("0");
        assertThat(redis.opsForHash().hasKey(key(id), "codeHash")).isFalse();   // the old code stays gone
        assertThat(resend(id.toString()).statusCode()).isEqualTo(202);         // asking again works
    }

    // ── AC-6: after 5 resends, a 6th → 429 CODE_LIMIT ──────────────────────────────────────────────

    @Test
    @ApiTest("resendSignupCode")
    void ac6_theSixthResendIs429CodeLimitWithoutAWait() throws Exception {
        String email = unique("ac6");
        UUID id = start(email, "ac6_user");
        for (int left = 4; left >= 0; left--) {
            later();
            redis.delete("code_count:{" + email + "}");   // only the per sign-up limit is tested here
            assertThat(resend(id.toString()).then().statusCode(202).extract().jsonPath().getInt("resendsLeft"))
                    .isEqualTo(left);
        }
        later();
        redis.delete("code_count:{" + email + "}");

        Response reply = resend(id.toString());

        assertError(reply, 429, "CODE_LIMIT");
        assertThat(reply.jsonPath().getString("error.details.retryAfterSec")).isNull();   // waiting does not help
        assertThat(reply.header("Retry-After")).isNull();
        assertThat(sentTo(email)).hasSize(6);
    }

    // ── each status of the operation ────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("resendSignupCode")
    void anUnknownOrEndedSignupIs404() {
        assertError(resend(Ids.newId().toString()), 404, "SIGNUP_NOT_FOUND");
    }

    @Test
    @ApiTest("resendSignupCode")
    void aSignupIdThatIsNotAUuidIs404() {
        assertError(resend("not-a-signup"), 404, "SIGNUP_NOT_FOUND");
    }

    @Test
    @ApiTest("resendSignupCode")
    void aSignupReplacedByANewerOneOfTheEmailIs410() throws Exception {
        String email = unique("replaced");
        UUID older = start(email, "older_name");
        later();
        start(email, "newer_name");
        later();

        assertError(resend(older.toString()), 410, "SIGNUP_REPLACED");
        assertThat(sentTo(email)).hasSize(2);
    }

    // ── never in logs ─────────────────────────────────────────────────────────────────────────────

    @Test
    void noCodeOrEmailIsLogged(CapturedOutput output) throws Exception {
        String email = unique("logs");
        UUID id = start(email, "logs_user");
        later();
        resend(id.toString()).then().statusCode(202);

        assertThat(output.getAll()).contains("signup.code_resent").contains("example.test")
                .doesNotContain(email).doesNotContain(lastCode(email));
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────

    /** Starts a sign-up through ACC-03's endpoint; its first code goes out. */
    private UUID start(String email, String username) {
        Response reply = given().port(port).contentType("application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .body(Map.of("firstName", "Ann", "lastName", "Lee", "username", username, "email", email,
                        "password", "Secret12", "passwordConfirm", "Secret12"))
                .post("/v1/signups");
        return UUID.fromString(reply.then().statusCode(202).extract().jsonPath().getString("signupId"));
    }

    private Response resend(String signupId) {
        return given().port(port).post("/v1/signups/" + signupId + "/resend");
    }

    /** 60 s or more have passed since the last code of every email: the cooldowns are over. */
    private static void later() {
        List<String> cooldowns = new ArrayList<>(redis.keys("code_cooldown:*"));
        if (!cooldowns.isEmpty()) {
            redis.delete(cooldowns);
        }
    }

    private static String key(UUID id) {
        return "signup:{" + id + "}";
    }

    private static String cooldown(String email) {
        return "code_cooldown:{" + email + "}";
    }

    private static void assertError(Response reply, int status, String code) {
        String body = reply.then().statusCode(status).extract().asString();
        ErrorSchema.assertValid(body);
        assertThat(reply.jsonPath().getString("error.code")).isEqualTo(code);
    }

    /** An address no other test uses, starting with "a" (the mask in AC-1). */
    private static String unique(String test) {
        return "a" + test.toLowerCase(Locale.ROOT) + "." + Ids.newId().toString().substring(24) + "@example.test";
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
