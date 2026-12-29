package com.sparta.account.reset;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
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
import com.sparta.account.signup.SignupCodes;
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
 * POST /v1/password-resets and its resend on a whole Account with PostgreSQL, Redis and LocalStack SES (ACC-08 AC-1 to
 * AC-6, the contract test, each status, the Idempotency-Key, SES and Redis down, nothing secret in the logs). The
 * lookup and the email run after the reply, so the tests wait for their result: an email in LocalStack, or the reset in
 * Redis. Time passing is set on the Redis keys: the cooldowns deleted is "60 s later". Verify (ACC-09) is not built
 * yet: "the old code stops working" is checked on the stored reset, the one verify will read.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class ResetApiTest {

    static final String FROM = "no-reply@sparta.test";
    static final ObjectMapper JSON = new ObjectMapper();
    static final ContractSchema RESET_STARTED = ContractSchema.of("ResetStarted");
    static final Duration WAIT = Duration.ofSeconds(15);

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
        sql.update("DELETE FROM users");
    }

    // ── AC-1: an account and an unknown email → the same 202, in the same time ─────────────────────

    @Test
    @ApiTest("startPasswordReset")
    void ac1_anAccountAndAnUnknownEmailGetTheSame202() throws Exception {
        String known = unique("ac1known");
        account(known, "CUSTOMER", "ACTIVE");
        String unknown = unique("ac1unknown");

        Response forKnown = start(known);
        Response forUnknown = start(unknown);

        for (Response reply : List.of(forKnown, forUnknown)) {
            String body = reply.then().statusCode(202).header("Cache-Control", "no-store").extract().asString();
            RESET_STARTED.assertValid(body);
            assertThat(reply.jsonPath().getMap("$").keySet())
                    .containsExactlyInAnyOrder("resetId", "codeExpiresInSec", "resendAfterSec");
            assertThat(reply.jsonPath().getInt("codeExpiresInSec")).isEqualTo(600);
            assertThat(reply.jsonPath().getInt("resendAfterSec")).isEqualTo(60);
        }
        assertThat(forKnown.jsonPath().getString("resetId")).isNotEqualTo(forUnknown.jsonPath().getString("resetId"));
    }

    @Test
    @ApiTest("startPasswordReset")
    void ac1_theReplyTakesTheSameTimeForAnAccountAndAnUnknownEmail() {   // the timing check, over 50 runs each
        String known = unique("timeknown");
        account(known, "CUSTOMER", "ACTIVE");
        String unknown = unique("timeunknown");
        for (int i = 0; i < 5; i++) {   // warm up
            start(known);
            start(unknown);
        }
        List<Long> knownMs = new ArrayList<>();
        List<Long> unknownMs = new ArrayList<>();
        for (int i = 0; i < 50; i++) {   // in turns, so a slow moment of the machine hits both
            knownMs.add(timed(known));
            unknownMs.add(timed(unknown));
        }

        assertThat(Math.abs(median(knownMs) - median(unknownMs))).isLessThanOrEqualTo(20);
    }

    // ── AC-2: an active account → one email with a 6-digit code ──────────────────────────────────────

    @Test
    @ApiTest("startPasswordReset")
    void ac2_anActiveAccountGetsOneEmailWithASixDigitCode() throws Exception {
        String email = unique("ac2");
        UUID userId = account(email, "CUSTOMER", "ACTIVE");

        UUID resetId = resetIdOf(start(email.toUpperCase(Locale.ROOT)));   // any capitals

        List<JsonNode> sent = waitForEmails(email, 1);
        assertThat(sent.get(0).path("Subject").asText()).isEqualTo("Your SPARTA password reset code");
        String code = lastCode(email);
        assertThat(code).matches("[0-9]{6}");
        Map<Object, Object> reset = redis.opsForHash().entries(resetKey(email));
        assertThat(reset).containsEntry("resetId", resetId.toString()).containsEntry("userId", userId.toString())
                .containsEntry("decoy", "0").containsEntry("codeHash", SignupCodes.hash(resetId, code))
                .containsEntry("tries", "0").containsEntry("used", "0");
        assertThat(redis.opsForValue().get("reset_id:{" + resetId + "}")).isEqualTo(email);
    }

    @Test
    @ApiTest("startPasswordReset")
    void everyRoleGetsACode() throws Exception {   // FR-FP-09
        String vendor = unique("vendor");
        String admin = unique("admin");
        account(vendor, "VENDOR", "ACTIVE");
        account(admin, "SUPER_ADMIN", "ACTIVE");

        start(vendor).then().statusCode(202);
        start(admin).then().statusCode(202);

        assertThat(waitForEmails(vendor, 1)).hasSize(1);
        assertThat(waitForEmails(admin, 1)).hasSize(1);
    }

    // ── AC-3: suspended, removed, invited and sign-up-only → no email, the same 202, a decoy ─────────

    @Test
    @ApiTest("startPasswordReset")
    void ac3_accountsThatAreNotActiveAndSignUpOnlyEmailsGetNoEmailButADecoy() throws Exception {
        String suspended = unique("suspended");
        String removed = unique("removed");
        String invited = unique("invited");
        String signupOnly = unique("signuponly");
        account(suspended, "CUSTOMER", "SUSPENDED");
        account(removed, "CUSTOMER", "REMOVED");
        account(invited, "VENDOR", "INVITED");
        redis.opsForValue().set("signup_email:{" + signupOnly + "}", Ids.newId().toString(), Duration.ofHours(1));

        for (String email : List.of(suspended, removed, invited, signupOnly)) {
            Response reply = start(email);
            RESET_STARTED.assertValid(reply.then().statusCode(202).extract().asString());
            waitFor(() -> redis.hasKey(resetKey(email)));
            assertThat(redis.opsForHash().entries(resetKey(email))).containsEntry("decoy", "1")
                    .containsEntry("userId", "").containsEntry("resetId", resetIdOf(reply).toString());
        }
        String real = unique("ac3real");   // sent after the four: once its email is in, theirs would be too
        account(real, "CUSTOMER", "ACTIVE");
        start(real);
        waitForEmails(real, 1);
        for (String email : List.of(suspended, removed, invited, signupOnly)) {
            assertThat(sentTo(email)).isEmpty();
        }
        assertThat(redis.opsForValue().get("signup_email:{" + signupOnly + "}")).isNotNull();   // not touched
    }

    // ── AC-4: a reset started twice → the first one is replaced ──────────────────────────────────────

    @Test
    @ApiTest("startPasswordReset")
    void ac4_aSecondResetReplacesTheFirst() throws Exception {
        String email = unique("ac4");
        account(email, "CUSTOMER", "ACTIVE");
        UUID first = resetIdOf(start(email));
        waitForEmails(email, 1);
        later();

        UUID second = resetIdOf(start(email));

        waitForEmails(email, 2);
        assertThat(redis.opsForHash().get(resetKey(email), "resetId")).isEqualTo(second.toString());
        assertThat(redis.opsForHash().get(resetKey(email), "codeHash"))
                .isEqualTo(SignupCodes.hash(second, lastCode(email)));
        assertThat(redis.opsForValue().get("reset_id:{" + first + "}")).isEqualTo(email);   // CODE_REPLACED, ACC-09
        assertError(resend(first.toString()), 404, "RESET_NOT_FOUND");
    }

    // ── AC-5: 5 codes this hour → 202 and no email; resend → 429 CODE_LIMIT ─────────────────────────

    @Test
    @ApiTest("startPasswordReset")
    @ApiTest("resendPasswordResetCode")
    void ac5_atTheHourlyLimitTheStartIs202WithNoEmailAndTheResend429(CapturedOutput output) throws Exception {
        String email = unique("ac5");
        account(email, "CUSTOMER", "ACTIVE");
        UUID first = resetIdOf(start(email));
        waitForEmails(email, 1);
        later();
        redis.opsForValue().set(countKey(email), "5", Duration.ofMinutes(30));   // sign-up and reset codes together

        start(email).then().statusCode(202);

        waitFor(() -> output.getAll().contains("reset.not_started"));
        assertThat(sentTo(email)).hasSize(1);
        assertThat(redis.opsForHash().get(resetKey(email), "resetId")).isEqualTo(first.toString());

        Response reply = resend(first.toString());
        assertError(reply, 429, "CODE_LIMIT");
        assertThat(reply.jsonPath().getInt("error.details.retryAfterSec")).isBetween(1790, 1800);
        assertThat(sentTo(email)).hasSize(1);
    }

    // ── AC-6: a decoy and a real reset resent within 60 s → both 429 RESEND_TOO_SOON ────────────────

    @Test
    @ApiTest("resendPasswordResetCode")
    void ac6_aRealAndADecoyResetResentWithin60SecondsBothGet429() {
        String real = unique("ac6real");
        account(real, "CUSTOMER", "ACTIVE");
        String decoy = unique("ac6decoy");
        UUID realId = resetIdOf(start(real));
        UUID decoyId = resetIdOf(start(decoy));
        waitFor(() -> redis.hasKey(resetKey(real)) && redis.hasKey(resetKey(decoy)));

        Response forReal = resend(realId.toString());
        Response forDecoy = resend(decoyId.toString());

        for (Response reply : List.of(forReal, forDecoy)) {
            assertError(reply, 429, "RESEND_TOO_SOON");
            assertThat(reply.jsonPath().getInt("error.details.retryAfterSec")).isBetween(50, 60);
            assertThat(Integer.parseInt(reply.header("Retry-After"))).isBetween(50, 60);
        }
    }

    // ── resend ────────────────────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("resendPasswordResetCode")
    void aResendOfARealReset60SecondsLaterIs202WithANewEmailAndOnlyTheNewCodeStored() throws Exception {
        String email = unique("resend");
        account(email, "CUSTOMER", "ACTIVE");
        UUID resetId = resetIdOf(start(email));
        waitForEmails(email, 1);
        later();

        Response reply = resend(resetId.toString());

        RESET_STARTED.assertValid(reply.then().statusCode(202).extract().asString());
        assertThat(reply.jsonPath().getString("resetId")).isEqualTo(resetId.toString());
        waitForEmails(email, 2);
        assertThat(redis.opsForHash().get(resetKey(email), "codeHash"))
                .isEqualTo(SignupCodes.hash(resetId, lastCode(email)));
        assertThat(redis.opsForValue().get(countKey(email))).isEqualTo("2");
    }

    @Test
    @ApiTest("resendPasswordResetCode")
    void aResendOfADecoyIs202TooAndSendsNothing() throws Exception {
        String email = unique("resenddecoy");
        UUID resetId = resetIdOf(start(email));
        waitFor(() -> redis.hasKey(resetKey(email)));
        String oldHash = String.valueOf(redis.opsForHash().get(resetKey(email), "codeHash"));
        later();

        Response reply = resend(resetId.toString());

        RESET_STARTED.assertValid(reply.then().statusCode(202).extract().asString());
        assertThat(redis.opsForHash().get(resetKey(email), "codeHash")).isNotEqualTo(oldHash);
        assertThat(redis.opsForValue().get(countKey(email))).isEqualTo("2");
        assertThat(sentTo(email)).isEmpty();
    }

    @Test
    @ApiTest("resendPasswordResetCode")
    void anUnknownResetOrOneThatIsNotAUuidIs404() {
        assertError(resend(Ids.newId().toString()), 404, "RESET_NOT_FOUND");
        assertError(resend("not-a-reset"), 404, "RESET_NOT_FOUND");
    }

    // ── each status of start ─────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("startPasswordReset")
    void aBadOrMissingEmailIs400FieldInvalid() {
        for (Map<String, Object> body : List.<Map<String, Object>>of(Map.of("email", "not-an-email"),
                Map.of("email", "a".repeat(250) + "@x.io"), Map.of())) {
            Response reply = given().port(port).contentType("application/json")
                    .header("Idempotency-Key", UUID.randomUUID().toString()).body(body).post("/v1/password-resets");
            assertError(reply, 400, "FIELD_INVALID");
            assertThat(reply.jsonPath().getString("error.field")).isEqualTo("email");
        }
    }

    @Test
    @ApiTest("startPasswordReset")
    void theSameIdempotencyKeyAgainGetsTheSameReplyAndNoSecondCode() throws Exception {
        String email = unique("idem");
        account(email, "CUSTOMER", "ACTIVE");
        String key = UUID.randomUUID().toString();

        Response first = start(email, key);
        waitForEmails(email, 1);
        later();
        Response again = start(email, key);

        assertThat(again.then().statusCode(202).extract().asString()).isEqualTo(first.asString());
        Thread.sleep(1000);   // a second start would have sent by now
        assertThat(sentTo(email)).hasSize(1);
        assertThat(redis.opsForValue().get(countKey(email))).isEqualTo("1");
    }

    @Test
    @ApiTest("startPasswordReset")
    void withoutAnIdempotencyKeyItIs400() {
        Response reply = given().port(port).contentType("application/json").body(Map.of("email", unique("nokey")))
                .post("/v1/password-resets");

        assertThat(reply.statusCode()).isEqualTo(400);
        ErrorSchema.assertValid(reply.asString());
    }

    // ── after the reply: SES down, Redis down ────────────────────────────────────────────────────────

    @Test
    @ApiTest("startPasswordReset")
    void sesDownAfterTheReplyGivesTheSendBackAndTheResendWorks(CapturedOutput output) throws Exception {
        String email = unique("sesdown");
        account(email, "CUSTOMER", "ACTIVE");
        Response reply;
        pause(aws);
        try {
            reply = start(email);
            reply.then().statusCode(202);   // the person sees no error (FR-FP-02)
            waitFor(() -> output.getAll().contains("reset.email_failed"));
        } finally {
            unpause(aws);
        }
        UUID resetId = resetIdOf(reply);

        assertThat(redis.hasKey(cooldownKey(email))).isFalse();
        assertThat(redis.hasKey(countKey(email))).isFalse();
        assertThat(redis.opsForHash().hasKey(resetKey(email), "codeHash")).isFalse();
        assertThat(redis.opsForHash().get(resetKey(email), "resetId")).isEqualTo(resetId.toString());

        resend(resetId.toString()).then().statusCode(202);
        waitForEmails(email, 1);
        assertThat(redis.opsForHash().get(resetKey(email), "codeHash"))
                .isEqualTo(SignupCodes.hash(resetId, lastCode(email)));
    }

    @Test
    @ApiTest("startPasswordReset")
    void redisDownStillGets202AndTheStepAfterTheReplyLogsAnError(CapturedOutput output) throws Exception {
        String email = unique("redisdown");
        account(email, "CUSTOMER", "ACTIVE");
        Response reply;
        pause(redisContainer);
        try {
            reply = start(email);
            waitFor(() -> output.getAll().contains("reset.failed"));
        } finally {
            unpause(redisContainer);
        }

        RESET_STARTED.assertValid(reply.then().statusCode(202).extract().asString());
        assertThat(sentTo(email)).isEmpty();
        assertThat(output.getAll()).doesNotContain(email);
    }

    // ── metric and logs ──────────────────────────────────────────────────────────────────────────────

    @Test
    void theMetricCountsRealAndDecoyResets() {
        double real = count("real");
        double decoy = count("decoy");
        String email = unique("metric");
        account(email, "CUSTOMER", "ACTIVE");

        start(email);
        start(unique("metricdecoy"));

        waitFor(() -> count("real") == real + 1 && count("decoy") == decoy + 1);
        assertThat(count("real")).isEqualTo(real + 1);
        assertThat(count("decoy")).isEqualTo(decoy + 1);
    }

    @Test
    void noEmailCodeOrDecoyIsLogged(CapturedOutput output) throws Exception {
        String email = unique("logs");
        account(email, "CUSTOMER", "ACTIVE");
        String decoy = unique("logsdecoy");
        UUID resetId = resetIdOf(start(email));
        UUID decoyId = resetIdOf(start(decoy));
        waitForEmails(email, 1);
        waitFor(() -> output.getAll().contains(decoyId.toString()));   // its reset.started line

        assertThat(output.getAll()).contains(resetId.toString()).doesNotContain(email).doesNotContain(decoy)
                .doesNotContain(lastCode(email)).doesNotContainIgnoringCase("decoy");
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────

    private Response start(String email) {
        return start(email, UUID.randomUUID().toString());
    }

    private Response start(String email, String idempotencyKey) {
        return given().port(port).contentType("application/json").header("Idempotency-Key", idempotencyKey)
                .body(Map.of("email", email)).post("/v1/password-resets");
    }

    private Response resend(String resetId) {
        return given().port(port).post("/v1/password-resets/" + resetId + "/resend");
    }

    private long timed(String email) {
        long begin = System.nanoTime();
        start(email).then().statusCode(202);
        return (System.nanoTime() - begin) / 1_000_000;
    }

    private static long median(List<Long> values) {
        List<Long> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        return sorted.get(sorted.size() / 2);
    }

    private double count(String kind) {
        var counter = meters.find(ResetService.METRIC).tag("kind", kind).counter();
        return counter == null ? 0 : counter.count();
    }

    private static UUID resetIdOf(Response reply) {
        return UUID.fromString(reply.then().statusCode(202).extract().jsonPath().getString("resetId"));
    }

    /** 60 s or more have passed since the last code of every email: the cooldowns are over. */
    private static void later() {
        List<String> cooldowns = new ArrayList<>(redis.keys("code_cooldown:*"));
        if (!cooldowns.isEmpty()) {
            redis.delete(cooldowns);
        }
    }

    private UUID account(String email, String role, String status) {
        UUID id = Ids.newId();
        String name = email.substring(0, email.indexOf('@')).replace('.', '_');
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name, vendor_name) "
                + "VALUES (?, ?, ?, ?, ?, 'Ann', 'Lee', ?)", id, role, status, email,
                "CUSTOMER".equals(role) ? name : null, "VENDOR".equals(role) ? name : null);
        return id;
    }

    private static String resetKey(String email) {
        return "reset:{" + email.toLowerCase(Locale.ROOT) + "}";
    }

    private static String cooldownKey(String email) {
        return "code_cooldown:{" + email + "}";
    }

    private static String countKey(String email) {
        return "code_count:{" + email + "}";
    }

    private static void assertError(Response reply, int status, String code) {
        String body = reply.then().statusCode(status).extract().asString();
        ErrorSchema.assertValid(body);
        assertThat(reply.jsonPath().getString("error.code")).isEqualTo(code);
    }

    /** An address no other test uses, in lower case. */
    private static String unique(String test) {
        return test.toLowerCase(Locale.ROOT) + "." + Ids.newId().toString().substring(24) + "@example.test";
    }

    private static void waitFor(BooleanSupplier done) {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("not done within " + WAIT);
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted", e);
            }
        }
    }

    private static List<JsonNode> waitForEmails(String to, int count) {
        waitFor(() -> {
            try {
                return sentTo(to).size() >= count;
            } catch (Exception e) {
                return false;
            }
        });
        try {
            return sentTo(to);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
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
