package com.sparta.account.admin;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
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
import com.sparta.account.jwt.TestKeys;
import com.sparta.account.password.PasswordHasher;
import com.sparta.account.session.RefreshTokens;
import com.sparta.account.signup.TestRedis;
import com.sparta.account.vendor.VendorInvites;
import com.sparta.contracts.account.v1.AccountChanged;
import com.sparta.contracts.account.v1.AccountServiceGrpc;
import com.sparta.contracts.account.v1.AccountStatus;
import com.sparta.contracts.account.v1.InviteStatus;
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
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.stub.MetadataUtils;

/**
 * AccountService/SuspendAccount and ReactivateAccount with expected_role VENDOR (GraphQL suspendVendor,
 * reactivateVendor) on a whole Account with PostgreSQL and Redis (ACC-16 AC-3, AC-4, the CR-25 reply, the access
 * tests per role). The vendor's sessions come from real logins; an invited vendor's link from VendorInvites, as
 * CreateVendor makes it, and its inspect and accept are the real REST calls.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + VendorStatusApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
class VendorStatusApiTest {

    static final String SERVER = "account-vendor-status-test";
    static final String PASSWORD = "Secret12";
    static final String REASON = "copied films";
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
    VendorInvites invites;

    @Autowired
    PlatformTransactionManager transactions;

    final RefreshTokens tokens = new RefreshTokens();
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
        sql.update("DELETE FROM vendor_invites");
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

    // ── AC-3: an active vendor suspended as a customer is ───────────────────────────────────────────

    @Test
    @ApiTest("AccountService/SuspendAccount")
    @ApiTest("Mutation.suspendVendor")
    @AccessTest(value = "Mutation.suspendVendor", role = "SUPER_ADMIN")
    void ac3_aVendorIsSuspendedLoggedEmailedAnnouncedAndLoggedOutWithTheReasonInTheReply() throws Exception {
        String email = unique("ac3");
        UUID vendor = vendor(email, "Code Club", "ACTIVE");
        String laptop = login(email);

        AccountChanged reply = asAdmin().suspendAccount(suspend(vendor, Role.VENDOR));

        assertThat(reply.getChanged()).isTrue();
        assertThat(reply.getRole()).isEqualTo(Role.VENDOR);
        assertThat(reply.getStatus()).isEqualTo(AccountStatus.SUSPENDED);
        assertThat(reply.hasCustomer()).isFalse();
        assertThat(reply.getVendor().getId()).isEqualTo(vendor.toString());
        assertThat(reply.getVendor().getSuspensionReason()).isEqualTo(REASON);   // CR-25
        assertThat(reply.getVendor().hasSuspendedAt()).isTrue();
        assertThat(sql.queryForMap("SELECT target_role, action, reason FROM action_log"))
                .containsEntry("target_role", "VENDOR").containsEntry("action", "SUSPEND")
                .containsEntry("reason", REASON);
        Map<String, Object> event = sql.queryForMap("SELECT * FROM outbox WHERE destination LIKE 'topic:%'");
        EventContract.assertValid("account.suspended", envelope(event));
        assertThat(JSON.readTree(event.get("payload").toString()))
                .isEqualTo(JSON.readTree("{\"userId\":\"" + vendor + "\",\"role\":\"VENDOR\"}"));
        String mail = sql.queryForObject("SELECT payload::text FROM outbox WHERE destination = "
                + "'email:account_suspended'", String.class);
        assertThat(JSON.readTree(mail).path("templateData").path("name").asText()).isEqualTo("Code Club");
        assertThat(mail).doesNotContain(REASON);
        assertThat(refresh(laptop)).isEqualTo(401);   // the session ended at once
        assertThat(login(email, PASSWORD)).isEqualTo(403);
        // Their videos staying listed for customers (E-4) and their uploads stopping (FR-VM-08) are Video's, on this
        // event (VID-18, VID-02).
    }

    @Test
    @ApiTest("AccountService/ReactivateAccount")
    @ApiTest("Mutation.reactivateVendor")
    @AccessTest(value = "Mutation.reactivateVendor", role = "SUPER_ADMIN")
    void anActiveVendorReactivatedIsActiveWithoutTheReasonAndLogsInAgain() throws Exception {
        String email = unique("back");
        UUID vendor = vendor(email, "Back Club", "ACTIVE");
        asAdmin().suspendAccount(suspend(vendor, Role.VENDOR));
        sql.update("DELETE FROM outbox");

        AccountChanged reply = asAdmin().reactivateAccount(reactivate(vendor));

        assertThat(reply.getChanged()).isTrue();
        assertThat(reply.getStatus()).isEqualTo(AccountStatus.ACTIVE);
        assertThat(reply.getVendor().hasSuspensionReason()).isFalse();   // CR-25: both null after reactivate
        assertThat(reply.getVendor().hasSuspendedAt()).isFalse();
        Map<String, Object> event = sql.queryForMap("SELECT * FROM outbox WHERE destination LIKE 'topic:%'");
        EventContract.assertValid("account.reactivated", envelope(event));
        assertThat(JSON.readTree(event.get("payload").toString()).path("role").asText()).isEqualTo("VENDOR");
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox WHERE destination = 'email:account_reactivated'",
                Long.class)).isEqualTo(1);
        assertThat(login(email, PASSWORD)).isEqualTo(200);
        assertThat(asAdmin().reactivateAccount(reactivate(vendor)).getChanged()).isFalse();   // FR-VM-10
    }

    // ── AC-4: an INVITED vendor suspended, then reactivated, is INVITED and the link works ───────────

    @Test
    @ApiTest("AccountService/SuspendAccount")
    @ApiTest("AccountService/ReactivateAccount")
    void ac4_anInvitedVendorSuspendedLosesTheLinkAndReactivatedIsInvitedWithTheLinkWorkingAgain() {
        UUID vendor = vendor(unique("ac4"), "Invited Club", null);
        String token = link(vendor);

        AccountChanged suspended = asAdmin().suspendAccount(suspend(vendor, Role.VENDOR));
        assertThat(suspended.getStatus()).isEqualTo(AccountStatus.SUSPENDED);
        assertThat(inspect(token)).isEqualTo(410);   // INVITE_EXPIRED while suspended (ACC-15)
        assertThat(asAdmin().suspendAccount(suspend(vendor, Role.VENDOR)).getChanged()).isFalse();

        AccountChanged back = asAdmin().reactivateAccount(reactivate(vendor));

        assertThat(back.getChanged()).isTrue();
        assertThat(back.getStatus()).isEqualTo(AccountStatus.INVITED);   // not ACTIVE: no password yet
        assertThat(back.getVendor().getInviteStatus()).isEqualTo(InviteStatus.SENT);
        assertThat(asAdmin().reactivateAccount(reactivate(vendor)).getChanged()).isFalse();   // INVITED is "back"
        assertThat(inspect(token)).isEqualTo(200);
        assertThat(accept(token)).isEqualTo(200);
        assertThat(sql.queryForObject("SELECT status FROM users WHERE id = ?", String.class, vendor))
                .isEqualTo("ACTIVE");
    }

    // ── not a vendor ──────────────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/SuspendAccount")
    @ApiTest("AccountService/ReactivateAccount")
    void aCustomerARemovedVendorOrAnUnknownIdWithVendorIsNotFound() {
        UUID customer = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name) "
                + "VALUES (?, 'CUSTOMER', 'ACTIVE', ?, 'ann_lee', 'Ann', 'Lee')", customer, unique("customer"));
        UUID removed = vendor(unique("removed"), "Gone Club", "REMOVED");

        for (UUID id : new UUID[] {customer, removed, admin, Ids.newId()}) {
            assertThat(error(() -> asAdmin().suspendAccount(suspend(id, Role.VENDOR))).code())
                    .isEqualTo(ErrorCode.NOT_FOUND);
            assertThat(error(() -> asAdmin().reactivateAccount(reactivate(id))).code()).isEqualTo(ErrorCode.NOT_FOUND);
        }
        assertThat(sql.queryForObject("SELECT count(*) FROM action_log", Long.class)).isZero();
    }

    // ── who may call ──────────────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/SuspendAccount")
    @ApiTest("AccountService/ReactivateAccount")
    @AccessTest(value = "Mutation.suspendVendor", role = "CUSTOMER")
    @AccessTest(value = "Mutation.suspendVendor", role = "VENDOR")
    @AccessTest(value = "Mutation.reactivateVendor", role = "CUSTOMER")
    @AccessTest(value = "Mutation.reactivateVendor", role = "VENDOR")
    void aCustomerOrVendorIsForbidden() {
        UUID vendor = vendor(unique("forbid"), "Forbid Club", "ACTIVE");

        for (String role : new String[] {"CUSTOMER", "VENDOR"}) {
            AccountServiceGrpc.AccountServiceBlockingStub caller = as(vendor, role);
            assertThat(error(() -> caller.suspendAccount(suspend(vendor, Role.VENDOR))).code())
                    .isEqualTo(ErrorCode.FORBIDDEN);
            assertThat(error(() -> caller.reactivateAccount(reactivate(vendor))).code())
                    .isEqualTo(ErrorCode.FORBIDDEN);
        }
        assertThat(sql.queryForObject("SELECT status FROM users WHERE id = ?", String.class, vendor))
                .isEqualTo("ACTIVE");
    }

    @Test
    @ApiTest("AccountService/SuspendAccount")
    @ApiTest("AccountService/ReactivateAccount")
    @AccessTest(value = "Mutation.suspendVendor", role = AccessTest.NO_TOKEN)
    @AccessTest(value = "Mutation.reactivateVendor", role = AccessTest.NO_TOKEN)
    void withoutAUserIsUnauthenticated() {
        UUID vendor = vendor(unique("nouser"), "Nobody Club", "ACTIVE");
        AccountServiceGrpc.AccountServiceBlockingStub anonymous = AccountServiceGrpc.newBlockingStub(channel);

        assertThat(error(() -> anonymous.suspendAccount(suspend(vendor, Role.VENDOR))).code())
                .isEqualTo(ErrorCode.UNAUTHENTICATED);
        assertThat(error(() -> anonymous.reactivateAccount(reactivate(vendor))).code())
                .isEqualTo(ErrorCode.UNAUTHENTICATED);
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────

    /** A vendor; status null is INVITED without a password, any other status has the test password. */
    private UUID vendor(String email, String name, String status) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, vendor_name, password_hash) VALUES (?, 'VENDOR', ?, ?, "
                + "?, ?)", id, status == null ? "INVITED" : status, email, name,
                status == null ? null : passwords.hash(PASSWORD));
        return id;
    }

    private String link(UUID vendor) {
        String token = tokens.newToken();
        new TransactionTemplate(transactions).executeWithoutResult(tx -> invites.add(vendor, RefreshTokens.hash(token),
                Instant.now().plus(48, ChronoUnit.HOURS)));
        return token;
    }

    private static SuspendAccountRequest suspend(UUID id, Role role) {
        return SuspendAccountRequest.newBuilder().setAccountId(id.toString()).setReason(REASON).setExpectedRole(role)
                .build();
    }

    private static ReactivateAccountRequest reactivate(UUID id) {
        return ReactivateAccountRequest.newBuilder().setAccountId(id.toString()).setExpectedRole(Role.VENDOR).build();
    }

    private AccountServiceGrpc.AccountServiceBlockingStub asAdmin() {
        return as(admin, "SUPER_ADMIN");
    }

    private AccountServiceGrpc.AccountServiceBlockingStub as(UUID userId, String role) {
        Metadata headers = new Metadata();
        headers.put(CallerContext.USER_ID, userId.toString());
        headers.put(CallerContext.USER_ROLE, role);
        return AccountServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    private static SpartaException error(Runnable call) {
        StatusRuntimeException e = catchThrowableOfType(StatusRuntimeException.class, call::run);
        assertThat(e).as("the call should fail").isNotNull();
        return GrpcErrorMapper.toException(e);
    }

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

    private int inspect(String token) {
        return given().port(port).contentType("application/json").body(Map.of("token", token))
                .post("/v1/invites/inspect").statusCode();
    }

    private int accept(String token) {
        return given().port(port).contentType("application/json")
                .body(Map.of("token", token, "password", PASSWORD, "passwordConfirm", PASSWORD))
                .post("/v1/invites/accept").statusCode();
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

    private static String unique(String test) {
        return test + "." + Ids.newId().toString().substring(24) + "@example.test";
    }
}
