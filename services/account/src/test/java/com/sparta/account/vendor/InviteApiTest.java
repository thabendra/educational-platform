package com.sparta.account.vendor;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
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
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sparta.account.ContractSchema;
import com.sparta.account.jwt.TestKeys;
import com.sparta.account.session.RefreshTokens;
import com.sparta.account.signup.TestRedis;
import com.sparta.contracts.test.EventContract;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.testing.ApiTest;
import com.sparta.platform.testing.ErrorSchema;

import io.restassured.response.Response;

/**
 * POST /v1/invites/inspect and /v1/invites/accept on a whole Account with PostgreSQL and Redis (ACC-15 AC-4, AC-5,
 * AC-6's old link, two accepts at once, a vendor suspended first, the password rules, the Super Admin's own link, and
 * nothing secret logged). The links are made as CreateVendor makes them, through VendorInvites; the email is step 2's.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class InviteApiTest {

    static final String PASSWORD = "Secret12";
    static final ObjectMapper JSON = new ObjectMapper();
    static final ContractSchema INVITE_INFO = ContractSchema.of("InviteInfo");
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
    VendorInvites invites;

    @Autowired
    PlatformTransactionManager transactions;

    final RefreshTokens tokens = new RefreshTokens();

    @BeforeEach
    void empty() {
        redis.execute(connection -> {
            connection.serverCommands().flushAll();
            return null;
        }, true);
        sql.update("DELETE FROM outbox");
        sql.update("DELETE FROM vendor_invites");
        sql.update("DELETE FROM users");
    }

    // ── inspect ───────────────────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("inspectInvite")
    void aValidLinkShowsTheRoleTheChannelTheMaskedEmailAndTheTime() {
        String email = unique("club");
        UUID vendor = vendor(email, "Code Club");
        Instant until = Instant.now().plus(48, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MILLIS);
        String token = link(vendor, until);

        Response reply = inspect(token);

        INVITE_INFO.assertValid(reply.then().statusCode(200).extract().asString());
        assertThat(reply.jsonPath().getString("role")).isEqualTo("VENDOR");
        assertThat(reply.jsonPath().getString("vendorName")).isEqualTo("Code Club");
        assertThat(reply.jsonPath().getString("emailMasked")).isEqualTo("c****@example.test");
        assertThat(Instant.parse(reply.jsonPath().getString("expiresAt"))).isEqualTo(until);
        assertThat(invites.find(RefreshTokens.hash(token)).orElseThrow().status())
                .isEqualTo(VendorInvites.Status.SENT);   // inspect changes nothing
    }

    @Test
    @ApiTest("inspectInvite")
    void theSuperAdminsOwnLinkHasNoChannel() {   // ACC-21 reuses the mechanism
        UUID admin = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email) VALUES (?, 'SUPER_ADMIN', 'INVITED', ?)", admin,
                unique("admin"));

        Response reply = inspect(link(admin, soon()));

        INVITE_INFO.assertValid(reply.then().statusCode(200).extract().asString());
        assertThat(reply.jsonPath().getString("role")).isEqualTo("SUPER_ADMIN");
        assertThat(reply.jsonPath().getString("vendorName")).isNull();
    }

    // ── AC-5 and AC-6: an old link ────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("inspectInvite")
    @ApiTest("acceptInvite")
    void ac5_aLink49HoursOldIsExpiredEvenWhileItsRowSaysSent() {
        UUID vendor = vendor(unique("ac5"), "Old Club");
        String token = link(vendor, Instant.now().minus(1, ChronoUnit.HOURS));   // made 49 h ago, 48 h valid

        assertError(inspect(token), 410, "INVITE_EXPIRED", null);
        assertError(accept(token, PASSWORD, PASSWORD), 410, "INVITE_EXPIRED", null);
        assertThat(sql.queryForObject("SELECT status FROM users WHERE id = ?", String.class, vendor))
                .isEqualTo("INVITED");
    }

    @Test
    @ApiTest("inspectInvite")
    @ApiTest("acceptInvite")
    void ac6_theLinkBeforeAResendIsExpired() {
        UUID vendor = vendor(unique("ac6"), "Resent Club");
        String old = link(vendor, soon());
        inTransaction(() -> invites.expireSent(vendor));   // what ResendVendorInvite does first
        String fresh = link(vendor, soon());

        assertError(inspect(old), 410, "INVITE_EXPIRED", null);
        assertError(accept(old, PASSWORD, PASSWORD), 410, "INVITE_EXPIRED", null);
        inspect(fresh).then().statusCode(200);
    }

    // ── AC-4: accept → ACTIVE, logged in, the link USED, account.reactivated ──────────────────────────

    @Test
    @ApiTest("acceptInvite")
    void ac4_acceptingSetsThePasswordActivatesLogsInAndUsesTheLink() throws Exception {
        String email = unique("ac4");
        UUID vendor = vendor(email, "Accept Club");
        String token = link(vendor, soon());

        Response reply = accept(token, PASSWORD, PASSWORD);

        AUTH_TOKENS.assertValid(reply.then().statusCode(200).extract().asString());
        assertThat(reply.jsonPath().getString("user.id")).isEqualTo(vendor.toString());
        assertThat(reply.jsonPath().getString("user.role")).isEqualTo("VENDOR");
        assertThat(reply.jsonPath().getString("home")).isEqualTo("CONTENT_RIGHTS");   // until ACC-22
        assertThat(reply.jsonPath().getLong("refreshTokenExpiresInSec")).isEqualTo(1800);   // no Remember me
        assertThat(sql.queryForMap("SELECT status, password_hash LIKE '$argon2id$%' AS hashed, version FROM users "
                + "WHERE id = ?", vendor)).containsEntry("status", "ACTIVE").containsEntry("hashed", true)
                .containsEntry("version", 1L);
        assertThat(sql.queryForMap("SELECT status, used_at IS NOT NULL AS used FROM vendor_invites WHERE user_id = ?",
                vendor)).containsEntry("status", "USED").containsEntry("used", true);
        Map<String, Object> event = sql.queryForMap("SELECT * FROM outbox");
        assertThat(event).containsEntry("type", "account.reactivated").containsEntry("aggregate_id", vendor)
                .containsEntry("aggregate_version", 1L);
        EventContract.assertValid("account.reactivated", envelope(event));
        assertThat(JSON.readTree(event.get("payload").toString()))
                .isEqualTo(JSON.readTree("{\"userId\":\"" + vendor + "\",\"role\":\"VENDOR\"}"));
        refresh(reply.jsonPath().getString("refreshToken")).then().statusCode(200);   // a real session

        assertError(accept(token, PASSWORD, PASSWORD), 409, "INVITE_USED", null);   // single use
        assertError(inspect(token), 409, "INVITE_USED", null);
        login(email, PASSWORD).then().statusCode(200);
    }

    @Test
    @ApiTest("acceptInvite")
    void twoAcceptsOfOneLinkAtOnceLetOnlyOneThrough() throws Exception {
        UUID vendor = vendor(unique("twice"), "Twice Club");
        String token = link(vendor, soon());
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> replies = new ArrayList<>();

        try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 2; i++) {
                replies.add(threads.submit(() -> {
                    go.await();
                    return accept(token, PASSWORD, PASSWORD).statusCode();
                }));
            }
            go.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> reply : replies) {
                statuses.add(reply.get());
            }
            assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        }
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox", Long.class)).isEqualTo(1);
    }

    @Test
    @ApiTest("inspectInvite")
    @ApiTest("acceptInvite")
    void aVendorSuspendedOrRemovedBeforeAcceptingFindsTheLinkExpired() {
        for (String status : new String[] {"SUSPENDED", "REMOVED"}) {
            UUID vendor = vendor(unique(status.toLowerCase()), "Held Club " + status);
            String token = link(vendor, soon());
            sql.update("UPDATE users SET status = ?, version = version + 1 WHERE id = ?", status, vendor);

            assertError(inspect(token), 410, "INVITE_EXPIRED", null);
            assertError(accept(token, PASSWORD, PASSWORD), 410, "INVITE_EXPIRED", null);
            assertThat(sql.queryForObject("SELECT status FROM users WHERE id = ?", String.class, vendor))
                    .isEqualTo(status);
            assertThat(invites.find(RefreshTokens.hash(token)).orElseThrow().status())
                    .isEqualTo(VendorInvites.Status.SENT);   // nothing changed
        }
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox", Long.class)).isZero();
    }

    // ── the fields ────────────────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("acceptInvite")
    void aPasswordThatBreaksTheRulesIsRefusedAndTheLinkStaysUsable() {
        UUID vendor = vendor(unique("rules"), "Rules Club");
        String token = link(vendor, soon());

        assertError(accept(token, "short1A", "short1A"), 400, "FIELD_INVALID", "password");
        assertError(accept(token, "alllowercase1", "alllowercase1"), 400, "FIELD_INVALID", "password");
        assertError(accept(token, null, PASSWORD), 400, "FIELD_INVALID", "password");
        assertError(accept(token, PASSWORD, null), 400, "FIELD_INVALID", "passwordConfirm");
        assertError(accept(token, PASSWORD, "Secret13"), 400, "PASSWORD_MISMATCH", "passwordConfirm");

        accept(token, PASSWORD, PASSWORD).then().statusCode(200);
    }

    @Test
    @ApiTest("inspectInvite")
    @ApiTest("acceptInvite")
    void aTokenOutsideTheContractIsFieldInvalidAndOneThatMatchesNoLinkIsNotFound() {
        for (String token : new String[] {null, "", "x".repeat(19), "x".repeat(201)}) {
            assertError(inspect(token), 400, "FIELD_INVALID", "token");
            assertError(accept(token, PASSWORD, PASSWORD), 400, "FIELD_INVALID", "token");
        }
        for (String token : new String[] {tokens.newToken(), "not-a-token-but-long-enough", "!".repeat(43)}) {
            assertError(inspect(token), 404, "INVITE_NOT_FOUND", null);
            assertError(accept(token, PASSWORD, PASSWORD), 404, "INVITE_NOT_FOUND", null);
        }
        given().port(port).contentType("application/json").body("{\"token\":\"" + tokens.newToken()
                + "\",\"extra\":1}").post("/v1/invites/inspect").then().statusCode(400);   // additionalProperties: false
    }

    @Test
    void theTokenThePasswordAndTheEmailAreNeverLogged(CapturedOutput output) {
        String email = unique("logs");
        UUID vendor = vendor(email, "Log Club");
        String token = link(vendor, soon());
        inspect(token).then().statusCode(200);
        accept(token, PASSWORD, PASSWORD).then().statusCode(200);

        assertThat(output.getAll()).contains("invite.accepted").contains(vendor.toString()).doesNotContain(token)
                .doesNotContain(RefreshTokens.hash(token)).doesNotContain(PASSWORD).doesNotContain(email);
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────

    private UUID vendor(String email, String name) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, vendor_name) VALUES (?, 'VENDOR', 'INVITED', ?, ?)",
                id, email, name);
        return id;
    }

    /** A SENT link, as CreateVendor and ResendVendorInvite make it; returns the emailed token. */
    private String link(UUID userId, Instant expiresAt) {
        String token = tokens.newToken();
        inTransaction(() -> invites.add(userId, RefreshTokens.hash(token), expiresAt));
        return token;
    }

    private static Instant soon() {
        return Instant.now().plus(48, ChronoUnit.HOURS);
    }

    private <T> T inTransaction(java.util.function.Supplier<T> work) {
        return new TransactionTemplate(transactions).execute(tx -> work.get());
    }

    private Response inspect(String token) {
        Map<String, Object> body = new HashMap<>();
        body.put("token", token);
        return given().port(port).contentType("application/json").body(body).post("/v1/invites/inspect");
    }

    private Response accept(String token, String password, String passwordConfirm) {
        Map<String, Object> body = new HashMap<>();
        body.put("token", token);
        body.put("password", password);
        body.put("passwordConfirm", passwordConfirm);
        return given().port(port).contentType("application/json").body(body).post("/v1/invites/accept");
    }

    private Response login(String email, String password) {
        return given().port(port).contentType("application/json")
                .body(Map.of("email", email, "password", password, "rememberMe", false)).post("/v1/auth/login");
    }

    private Response refresh(String refreshToken) {
        return given().port(port).contentType("application/json")
                .body(Map.of("refreshToken", refreshToken, "active", true)).post("/v1/auth/refresh");
    }

    private static void assertError(Response reply, int status, String code, String field) {
        String body = reply.then().statusCode(status).extract().asString();
        ErrorSchema.assertValid(body);
        assertThat(reply.jsonPath().getString("error.code")).isEqualTo(code);
        assertThat(reply.jsonPath().getString("error.field")).isEqualTo(field);
    }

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

    /** An address no other test uses, in lower case; its first letter is the test's. */
    private static String unique(String test) {
        return test + "." + Ids.newId().toString().substring(24) + "@example.test";
    }
}
