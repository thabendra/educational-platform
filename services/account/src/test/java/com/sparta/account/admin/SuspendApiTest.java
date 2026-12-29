package com.sparta.account.admin;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Timestamp;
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
import org.junit.jupiter.api.AfterEach;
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
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sparta.account.jwt.TestKeys;
import com.sparta.account.password.PasswordHasher;
import com.sparta.account.signup.TestRedis;
import com.sparta.contracts.account.v1.AccountChanged;
import com.sparta.contracts.account.v1.AccountServiceGrpc;
import com.sparta.contracts.account.v1.AccountStatus;
import com.sparta.contracts.account.v1.ReactivateAccountRequest;
import com.sparta.contracts.account.v1.SuspendAccountRequest;
import com.sparta.contracts.common.v1.Role;
import com.sparta.contracts.test.EventContract;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.GrpcErrorMapper;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.grpc.CallerContext;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.testing.AccessTest;
import com.sparta.platform.testing.ApiTest;

import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.stub.MetadataUtils;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * AccountService/SuspendAccount and ReactivateAccount (GraphQL suspendCustomer, reactivateCustomer) on a whole Account
 * with PostgreSQL and Redis (ACC-14 AC-1 to AC-6, the events against events.yaml, the access tests per role, the
 * metric, and the reason never logged). The real gRPC server is reached in memory with the caller metadata GraphQL
 * sends; the customer's sessions come from real logins (REST), and their refreshes show what still works.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + SuspendApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class SuspendApiTest {

    static final String SERVER = "account-suspend-test";
    static final String PASSWORD = "Secret12";
    static final String REASON = "posted spam in three groups";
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

    ManagedChannel channel;
    UUID admin;

    @BeforeEach
    void connect() {
        redis.execute(connection -> {
            connection.serverCommands().flushAll();
            return null;
        }, true);
        sql.update("DELETE FROM outbox");
        sql.update("DELETE FROM action_log");
        sql.update("DELETE FROM users");
        admin = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email) VALUES (?, 'SUPER_ADMIN', 'ACTIVE', ?)", admin,
                unique("admin"));
        channel = InProcessChannelBuilder.forName(SERVER).build();
    }

    @AfterEach
    void disconnect() {
        channel.shutdownNow();
    }

    // ── AC-1: suspended, logged, emailed, announced, and both devices out at once ───────────────────

    @Test
    @ApiTest("AccountService/SuspendAccount")
    @ApiTest("Mutation.suspendCustomer")
    @AccessTest(value = "Mutation.suspendCustomer", role = "SUPER_ADMIN")
    void ac1_aSuspensionIsLoggedEmailedAnnouncedAndEndsBothSessionsAtOnce() throws Exception {
        String email = unique("ac1");
        UUID mia = customer(email);
        String laptop = login(email);
        String phone = login(email);

        AccountChanged reply = asAdmin().suspendAccount(suspend(mia, REASON, Role.CUSTOMER));

        assertThat(reply.getChanged()).isTrue();
        assertThat(reply.getAccountId()).isEqualTo(mia.toString());
        assertThat(reply.getRole()).isEqualTo(Role.CUSTOMER);
        assertThat(reply.getStatus()).isEqualTo(AccountStatus.SUSPENDED);
        assertThat(reply.getCustomer().getId()).isEqualTo(mia.toString());
        assertThat(sql.queryForMap("SELECT status, suspension_reason, suspended_at IS NOT NULL AS since FROM users "
                + "WHERE id = ?", mia)).containsEntry("status", "SUSPENDED").containsEntry("suspension_reason", REASON)
                .containsEntry("since", true);
        assertThat(sql.queryForMap("SELECT actor_id, target_id, target_role, action, reason FROM action_log"))
                .containsEntry("actor_id", admin).containsEntry("target_id", mia)
                .containsEntry("target_role", "CUSTOMER").containsEntry("action", "SUSPEND")
                .containsEntry("reason", REASON);
        Map<String, Object> event = sql.queryForMap("SELECT * FROM outbox WHERE destination LIKE 'topic:%'");
        assertThat(event).containsEntry("type", "account.suspended").containsEntry("aggregate_id", mia);
        EventContract.assertValid("account.suspended", envelope(event));
        assertThat(JSON.readTree(event.get("payload").toString()))
                .isEqualTo(JSON.readTree("{\"userId\":\"" + mia + "\",\"role\":\"CUSTOMER\"}"));
        String mail = sql.queryForObject("SELECT payload::text FROM outbox WHERE destination = "
                + "'email:account_suspended'", String.class);
        assertThat(JSON.readTree(mail).path("to").asText()).isEqualTo(email);
        assertThat(JSON.readTree(mail).path("templateData").path("name").asText()).isEqualTo("Ann");
        assertThat(mail).doesNotContain(REASON);   // the reason is the Super Admin's only
        assertThat(refresh(laptop)).isEqualTo(401);
        assertThat(refresh(phone)).isEqualTo(401);
        assertThat(redis.keys("session:*")).isEmpty();
        assertThat(login(email, PASSWORD)).isEqualTo(403);   // ACCOUNT_SUSPENDED (ACC-06)
    }

    // ── AC-2: a double click → one log row, one email, one event ────────────────────────────────────

    @Test
    @ApiTest("AccountService/SuspendAccount")
    void ac2_twoSuspendsAtOnceWriteEverythingOnceAndTheSecondIsNoChange() throws Exception {
        UUID mia = customer(unique("ac2"));
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Boolean>> replies = new ArrayList<>();
        try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 2; i++) {
                replies.add(threads.submit(() -> {
                    go.await();
                    return asAdmin().suspendAccount(suspend(mia, REASON, Role.CUSTOMER)).getChanged();
                }));
            }
            go.countDown();
            List<Boolean> changed = new ArrayList<>();
            for (Future<Boolean> reply : replies) {
                changed.add(reply.get());
            }
            assertThat(changed).containsExactlyInAnyOrder(true, false);
        }
        assertThat(sql.queryForObject("SELECT count(*) FROM action_log", Long.class)).isEqualTo(1);
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox WHERE destination = 'email:account_suspended'",
                Long.class)).isEqualTo(1);
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox WHERE type = 'account.suspended'", Long.class))
                .isEqualTo(1);
    }

    // ── AC-3: the reason ─────────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/SuspendAccount")
    void ac3_anEmptyBlankOrTooLongReasonIsFieldInvalid() {
        UUID mia = customer(unique("ac3"));

        for (String reason : new String[] {"", "   ", "x".repeat(501)}) {
            SpartaException e = error(() -> asAdmin().suspendAccount(suspend(mia, reason, Role.CUSTOMER)));
            assertThat(e.code()).isEqualTo(ErrorCode.FIELD_INVALID);
            assertThat(e.field()).isEqualTo("reason");
        }
        assertThat(asAdmin().suspendAccount(suspend(mia, "  " + "😀".repeat(500) + " ", Role.CUSTOMER)).getChanged())
                .isTrue();   // 500 characters after trimming
        assertThat(sql.queryForObject("SELECT suspension_reason FROM users WHERE id = ?", String.class, mia))
                .isEqualTo("😀".repeat(500));
    }

    // ── AC-4: another role, or no such account ───────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/SuspendAccount")
    @ApiTest("AccountService/ReactivateAccount")
    void ac4_aVendorTheSuperAdminOrAnUnknownIdWithCustomerIsNotFound() {
        UUID vendor = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, vendor_name) VALUES (?, 'VENDOR', 'ACTIVE', ?, ?)",
                vendor, unique("vendor"), "Films " + vendor);

        for (UUID id : new UUID[] {vendor, admin, Ids.newId()}) {
            assertThat(error(() -> asAdmin().suspendAccount(suspend(id, REASON, Role.CUSTOMER))).code())
                    .isEqualTo(ErrorCode.NOT_FOUND);
            assertThat(error(() -> asAdmin().reactivateAccount(reactivate(id, Role.CUSTOMER))).code())
                    .isEqualTo(ErrorCode.NOT_FOUND);
        }
        assertThat(error(() -> asAdmin().suspendAccount(suspend(admin, REASON, Role.SUPER_ADMIN))).code())
                .isEqualTo(ErrorCode.NOT_FOUND);   // the Super Admin never suspends themself
        assertThat(sql.queryForObject("SELECT count(*) FROM action_log", Long.class)).isZero();
    }

    @Test
    @ApiTest("AccountService/SuspendAccount")
    void aRemovedCustomerIsNotFoundAndAnIdThatIsNotAUuidIsFieldInvalid() {
        UUID gone = customer(unique("gone"));
        sql.update("UPDATE users SET status = 'REMOVED', version = version + 1 WHERE id = ?", gone);

        assertThat(error(() -> asAdmin().suspendAccount(suspend(gone, REASON, Role.CUSTOMER))).code())
                .isEqualTo(ErrorCode.NOT_FOUND);
        SpartaException bad = error(() -> asAdmin().suspendAccount(SuspendAccountRequest.newBuilder()
                .setAccountId("not-an-id").setReason(REASON).setExpectedRole(Role.CUSTOMER).build()));
        assertThat(bad.code()).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(bad.field()).isEqualTo("accountId");
    }

    @Test
    @ApiTest("AccountService/SuspendAccount")
    void aVendorWaitsForAcc16() {   // decision D55 a: UNIMPLEMENTED, nothing changed
        UUID vendor = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, vendor_name) VALUES (?, 'VENDOR', 'ACTIVE', ?, ?)",
                vendor, unique("vendor"), "Films " + vendor);

        StatusRuntimeException e = catchThrowableOfType(StatusRuntimeException.class,
                () -> asAdmin().suspendAccount(suspend(vendor, REASON, Role.VENDOR)));

        assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.UNIMPLEMENTED);
        assertThat(sql.queryForObject("SELECT status FROM users WHERE id = ?", String.class, vendor))
                .isEqualTo("ACTIVE");
    }

    // ── AC-5: reactivate ─────────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/ReactivateAccount")
    @ApiTest("Mutation.reactivateCustomer")
    @AccessTest(value = "Mutation.reactivateCustomer", role = "SUPER_ADMIN")
    void ac5_aReactivationClearsTheReasonIsLoggedEmailedAnnouncedAndLoginWorksAgain() throws Exception {
        String email = unique("ac5");
        UUID mia = customer(email);
        asAdmin().suspendAccount(suspend(mia, REASON, Role.CUSTOMER));
        sql.update("DELETE FROM outbox");

        AccountChanged reply = asAdmin().reactivateAccount(reactivate(mia, Role.CUSTOMER));

        assertThat(reply.getChanged()).isTrue();
        assertThat(reply.getStatus()).isEqualTo(AccountStatus.ACTIVE);
        assertThat(sql.queryForMap("SELECT status, suspension_reason, suspended_at FROM users WHERE id = ?", mia))
                .containsEntry("status", "ACTIVE").containsEntry("suspension_reason", null)
                .containsEntry("suspended_at", null);
        assertThat(sql.queryForList("SELECT action FROM action_log ORDER BY created_at", String.class))
                .containsExactly("SUSPEND", "REACTIVATE");
        Map<String, Object> event = sql.queryForMap("SELECT * FROM outbox WHERE destination LIKE 'topic:%'");
        EventContract.assertValid("account.reactivated", envelope(event));
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox WHERE destination = 'email:account_reactivated'",
                Long.class)).isEqualTo(1);
        assertThat(login(email, PASSWORD)).isEqualTo(200);

        AccountChanged again = asAdmin().reactivateAccount(reactivate(mia, Role.CUSTOMER));
        assertThat(again.getChanged()).isFalse();   // FR-CM-09: nothing written
        assertThat(sql.queryForObject("SELECT count(*) FROM action_log", Long.class)).isEqualTo(2);
    }

    // ── AC-6: Account Redis down after the commit ────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/SuspendAccount")
    void ac6_redisDownAfterTheCommitKeepsTheSuspensionAndTheNextRefreshIsRefused(CapturedOutput output) {
        String email = unique("ac6");
        UUID mia = customer(email);
        String laptop = login(email);
        AccountChanged reply;
        pause(redisContainer);
        try {
            reply = asAdmin().suspendAccount(suspend(mia, REASON, Role.CUSTOMER));
        } finally {
            unpause(redisContainer);
        }

        assertThat(reply.getChanged()).isTrue();
        assertThat(sql.queryForObject("SELECT status FROM users WHERE id = ?", String.class, mia))
                .isEqualTo("SUSPENDED");
        assertThat(output.getAll()).contains("account.sessions_not_ended");
        assertThat(redis.keys("session:*")).hasSize(1);   // the clean-up was missed…
        assertThat(refresh(laptop)).isEqualTo(403);   // …and refresh refuses the SUSPENDED user (ACC-02)
    }

    // ── who may call ─────────────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/SuspendAccount")
    @ApiTest("AccountService/ReactivateAccount")
    @AccessTest(value = "Mutation.suspendCustomer", role = "CUSTOMER")
    @AccessTest(value = "Mutation.suspendCustomer", role = "VENDOR")
    @AccessTest(value = "Mutation.reactivateCustomer", role = "CUSTOMER")
    @AccessTest(value = "Mutation.reactivateCustomer", role = "VENDOR")
    void aCustomerOrVendorIsForbidden() {
        UUID mia = customer(unique("forbid"));

        for (String role : new String[] {"CUSTOMER", "VENDOR"}) {
            assertThat(error(() -> as(mia, role).suspendAccount(suspend(mia, REASON, Role.CUSTOMER))).code())
                    .isEqualTo(ErrorCode.FORBIDDEN);
            assertThat(error(() -> as(mia, role).reactivateAccount(reactivate(mia, Role.CUSTOMER))).code())
                    .isEqualTo(ErrorCode.FORBIDDEN);
        }
        assertThat(sql.queryForObject("SELECT status FROM users WHERE id = ?", String.class, mia)).isEqualTo("ACTIVE");
    }

    @Test
    @ApiTest("AccountService/SuspendAccount")
    @ApiTest("AccountService/ReactivateAccount")
    @AccessTest(value = "Mutation.suspendCustomer", role = AccessTest.NO_TOKEN)
    @AccessTest(value = "Mutation.reactivateCustomer", role = AccessTest.NO_TOKEN)
    void withoutAUserIsUnauthenticated() {
        UUID mia = customer(unique("nouser"));
        AccountServiceGrpc.AccountServiceBlockingStub anonymous = AccountServiceGrpc.newBlockingStub(channel);

        assertThat(error(() -> anonymous.suspendAccount(suspend(mia, REASON, Role.CUSTOMER))).code())
                .isEqualTo(ErrorCode.UNAUTHENTICATED);
        assertThat(error(() -> anonymous.reactivateAccount(reactivate(mia, Role.CUSTOMER))).code())
                .isEqualTo(ErrorCode.UNAUTHENTICATED);
    }

    // ── metric and logs ──────────────────────────────────────────────────────────────────────────────

    @Test
    void theMetricCountsRealChangesOnly() {
        double suspends = count("suspend");
        double reactivations = count("reactivate");
        UUID mia = customer(unique("metric"));

        asAdmin().suspendAccount(suspend(mia, REASON, Role.CUSTOMER));
        asAdmin().suspendAccount(suspend(mia, REASON, Role.CUSTOMER));   // no change
        asAdmin().reactivateAccount(reactivate(mia, Role.CUSTOMER));

        assertThat(count("suspend")).isEqualTo(suspends + 1);
        assertThat(count("reactivate")).isEqualTo(reactivations + 1);
    }

    @Test
    void theReasonAndTheEmailAreNeverLogged(CapturedOutput output) {
        String email = unique("logs");
        UUID mia = customer(email);

        asAdmin().suspendAccount(suspend(mia, REASON, Role.CUSTOMER));
        asAdmin().reactivateAccount(reactivate(mia, Role.CUSTOMER));

        assertThat(output.getAll()).contains("account.suspended").contains("account.reactivated")
                .contains(mia.toString()).contains(admin.toString()).doesNotContain(REASON).doesNotContain(email);
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────

    private static SuspendAccountRequest suspend(UUID id, String reason, Role role) {
        return SuspendAccountRequest.newBuilder().setAccountId(id.toString()).setReason(reason).setExpectedRole(role)
                .build();
    }

    private static ReactivateAccountRequest reactivate(UUID id, Role role) {
        return ReactivateAccountRequest.newBuilder().setAccountId(id.toString()).setExpectedRole(role).build();
    }

    private AccountServiceGrpc.AccountServiceBlockingStub asAdmin() {
        return as(admin, "SUPER_ADMIN");
    }

    /** A stub whose calls carry the user and role, as GraphQL sends them. */
    private AccountServiceGrpc.AccountServiceBlockingStub as(UUID userId, String role) {
        Metadata headers = new Metadata();
        headers.put(CallerContext.USER_ID, userId.toString());
        headers.put(CallerContext.USER_ROLE, role);
        return AccountServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    /** The call's error as the platform maps it back (code, field and details). */
    private static SpartaException error(Runnable call) {
        StatusRuntimeException e = catchThrowableOfType(StatusRuntimeException.class, call::run);
        assertThat(e).as("the call should fail").isNotNull();
        return GrpcErrorMapper.toException(e);
    }

    private UUID customer(String email) {
        UUID id = Ids.newId();
        String name = email.substring(0, email.indexOf('@')).replace('.', '_');
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name, password_hash) "
                + "VALUES (?, 'CUSTOMER', 'ACTIVE', ?, ?, 'Ann', 'Lee', ?)", id, email, name,
                passwords.hash(PASSWORD));
        return id;
    }

    /** A real login; returns its refresh token. */
    private String login(String email) {
        return given().port(port).contentType("application/json")
                .body(Map.of("email", email, "password", PASSWORD, "rememberMe", false))
                .post("/v1/auth/login").then().statusCode(200).extract().jsonPath().getString("refreshToken");
    }

    private int login(String email, String password) {
        return given().port(port).contentType("application/json")
                .body(Map.of("email", email, "password", password, "rememberMe", false))
                .post("/v1/auth/login").statusCode();
    }

    private int refresh(String refreshToken) {
        return given().port(port).contentType("application/json")
                .body(Map.of("refreshToken", refreshToken, "active", true)).post("/v1/auth/refresh").statusCode();
    }

    private double count(String action) {
        var counter = meters.find(AccountStatusService.METRIC).tag("action", action).counter();
        return counter == null ? 0 : counter.count();
    }

    /** An outbox row as the relay sends it: the envelope of events.yaml with the payload in it. */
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

    /** An address no other test uses, in lower case. */
    private static String unique(String test) {
        return test + "." + Ids.newId().toString().substring(24) + "@example.test";
    }

    private static void pause(GenericContainer<?> container) {
        DockerClientFactory.instance().client().pauseContainerCmd(container.getContainerId()).exec();
    }

    private static void unpause(GenericContainer<?> container) {
        DockerClientFactory.instance().client().unpauseContainerCmd(container.getContainerId()).exec();
    }
}
