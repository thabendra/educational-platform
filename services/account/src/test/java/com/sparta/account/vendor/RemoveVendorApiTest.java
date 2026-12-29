package com.sparta.account.vendor;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sparta.account.admin.AccountStatusService;
import com.sparta.account.jwt.TestKeys;
import com.sparta.account.password.PasswordHasher;
import com.sparta.account.session.RefreshTokens;
import com.sparta.account.signup.TestRedis;
import com.sparta.contracts.account.v1.AccountServiceGrpc;
import com.sparta.contracts.account.v1.AccountStatus;
import com.sparta.contracts.account.v1.CreateVendorRequest;
import com.sparta.contracts.account.v1.RemoveVendorRequest;
import com.sparta.contracts.account.v1.RenameVendorRequest;
import com.sparta.contracts.account.v1.Vendor;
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
import io.micrometer.core.instrument.MeterRegistry;

/**
 * AccountService/RemoveVendor (GraphQL removeVendor) on a whole Account with PostgreSQL and Redis (ACC-17 AC-1 to
 * AC-5, account.removed against events.yaml, the rename at the same moment, the access tests per role). Sessions come
 * from real logins. CreateVendor is not called (it emails): AC-3 checks the reserved name and email with the
 * create's own unique indexes, by its first step only, and EMAIL_ALREADY_REGISTERED / VENDOR_NAME_TAKEN come before
 * any email.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + RemoveVendorApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class RemoveVendorApiTest {

    static final String SERVER = "account-remove-vendor-test";
    static final String PASSWORD = "Secret12";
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
        sql.update("DELETE FROM vendor_invites");
        sql.update("DELETE FROM users");
        admin = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email) VALUES (?, 'SUPER_ADMIN', 'ACTIVE', ?)", admin,
                "admin@example.test");
        channel = InProcessChannelBuilder.forName(SERVER).build();
    }

    @AfterEach
    void disconnect() {
        channel.shutdownNow();
    }

    // ── AC-1: removed with the exact name: a tombstone, no sessions, one event, one log row ──────────

    @Test
    @ApiTest("AccountService/RemoveVendor")
    @ApiTest("Mutation.removeVendor")
    @AccessTest(value = "Mutation.removeVendor", role = "SUPER_ADMIN")
    void ac1_aVendorRemovedWithTheExactNameIsATombstoneWithoutSessionsAnnouncedAndLoggedOnce() throws Exception {
        UUID vendor = vendor("code.club@example.test", "Code Club", "ACTIVE");
        String laptop = login("code.club@example.test");
        double removes = count();

        Vendor reply = asAdmin().removeVendor(remove(vendor, "  Code Club "));

        assertThat(reply.getChanged()).isTrue();
        assertThat(reply.getStatus()).isEqualTo(AccountStatus.REMOVED);
        assertThat(reply.getVendorName()).isEqualTo("Code Club");
        assertThat(sql.queryForMap("SELECT status, password_hash, email, vendor_name, version FROM users WHERE id = ?",
                vendor)).containsEntry("status", "REMOVED").containsEntry("password_hash", null)
                .containsEntry("email", "code.club@example.test").containsEntry("vendor_name", "Code Club")
                .containsEntry("version", 2L);   // the login was 1; the tombstone keeps the email and the name
        assertThat(redis.keys("session:*")).isEmpty();
        assertThat(refresh(laptop)).isEqualTo(401);
        Map<String, Object> event = sql.queryForMap("SELECT * FROM outbox");
        assertThat(event).containsEntry("type", "account.removed").containsEntry("aggregate_id", vendor)
                .containsEntry("aggregate_version", 2L);
        EventContract.assertValid("account.removed", envelope(event));
        assertThat(JSON.readTree(event.get("payload").toString()))
                .isEqualTo(JSON.readTree("{\"userId\":\"" + vendor + "\",\"role\":\"VENDOR\"}"));
        assertThat(sql.queryForMap("SELECT actor_id, target_role, action, reason FROM action_log"))
                .containsEntry("actor_id", admin).containsEntry("target_role", "VENDOR")
                .containsEntry("action", "REMOVE_VENDOR").containsEntry("reason", null);
        assertThat(count()).isEqualTo(removes + 1);
    }

    @Test
    @ApiTest("AccountService/RemoveVendor")
    void aSuspendedOrInvitedVendorCanBeRemovedAndTheirSentLinkEnds() {
        UUID suspended = vendor("held@example.test", "Held Club", "SUSPENDED");
        UUID invited = vendor("new@example.test", "New Club", null);
        String token = new RefreshTokens().newToken();
        new TransactionTemplate(transactions).executeWithoutResult(tx -> invites.add(invited, RefreshTokens.hash(token),
                Instant.now().plus(48, ChronoUnit.HOURS)));

        assertThat(asAdmin().removeVendor(remove(suspended, "Held Club")).getStatus())
                .isEqualTo(AccountStatus.REMOVED);
        assertThat(asAdmin().removeVendor(remove(invited, "New Club")).getStatus()).isEqualTo(AccountStatus.REMOVED);

        assertThat(sql.queryForObject("SELECT status FROM vendor_invites WHERE user_id = ?", String.class, invited))
                .isEqualTo("EXPIRED");
        assertThat(given().port(port).contentType("application/json").body(Map.of("token", token))
                .post("/v1/invites/inspect").statusCode()).isEqualTo(410);
    }

    // ── AC-2: one capital letter different → MISMATCH, nothing changes ───────────────────────────────

    @Test
    @ApiTest("AccountService/RemoveVendor")
    void ac2_aNameWithADifferentCapitalLetterIsAMismatchAndChangesNothing() {
        UUID vendor = vendor("code.club@example.test", "Code Club", "ACTIVE");
        login("code.club@example.test");

        for (String typed : new String[] {"Code club", "CodeClub", "", "Code Club" + "x".repeat(50)}) {
            SpartaException e = error(() -> asAdmin().removeVendor(remove(vendor, typed)));
            assertThat(e.code()).as(typed).isEqualTo(ErrorCode.NAME_CONFIRMATION_MISMATCH);
            assertThat(e.field()).isEqualTo("typedName");
        }
        assertThat(sql.queryForMap("SELECT status, version FROM users WHERE id = ?", vendor))
                .containsEntry("status", "ACTIVE").containsEntry("version", 1L);   // the login's 1 only
        assertThat(redis.keys("session:*")).hasSize(1);
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox", Long.class)).isZero();
        assertThat(sql.queryForObject("SELECT count(*) FROM action_log", Long.class)).isZero();
    }

    // ── AC-3: the email and the name stay reserved ───────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/RemoveVendor")
    @ApiTest("AccountService/CreateVendor")
    void ac3_aRemovedVendorsEmailAndNameCanNotBeTakenAgain() {
        UUID vendor = vendor("code.club@example.test", "Code Club", "ACTIVE");
        asAdmin().removeVendor(remove(vendor, "Code Club"));

        SpartaException email = error(() -> asAdmin().createVendor(create("Other Club", "Code.Club@example.test")));
        SpartaException name = error(() -> asAdmin().createVendor(create("CODE CLUB", "other@example.test")));
        UUID other = vendor("mine@example.test", "Mine Club", "ACTIVE");
        SpartaException rename = error(() -> asAdmin().renameVendor(RenameVendorRequest.newBuilder()
                .setAccountId(other.toString()).setNewName("code club").build()));

        assertThat(email.code()).isEqualTo(ErrorCode.EMAIL_ALREADY_REGISTERED);
        assertThat(name.code()).isEqualTo(ErrorCode.VENDOR_NAME_TAKEN);
        assertThat(rename.code()).isEqualTo(ErrorCode.VENDOR_NAME_TAKEN);
        assertThat(sql.queryForObject("SELECT count(*) FROM users WHERE role = 'VENDOR'", Long.class)).isEqualTo(2);
    }

    // ── AC-4: a removed vendor can't log in ──────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/RemoveVendor")
    void ac4_aRemovedVendorsLoginIsInvalidCredentials() {
        UUID vendor = vendor("code.club@example.test", "Code Club", "ACTIVE");
        asAdmin().removeVendor(remove(vendor, "Code Club"));

        var reply = given().port(port).contentType("application/json")
                .body(Map.of("email", "code.club@example.test", "password", PASSWORD, "rememberMe", false))
                .post("/v1/auth/login");

        assertThat(reply.statusCode()).isEqualTo(401);
        assertThat(reply.jsonPath().getString("error.code")).isEqualTo("INVALID_CREDENTIALS");
    }

    // ── AC-5: twice → one log row, one event, the second changed false ───────────────────────────────

    @Test
    @ApiTest("AccountService/RemoveVendor")
    void ac5_aSecondRemoveIsChangedFalseWithOneLogRowAndOneEvent() {
        UUID vendor = vendor("code.club@example.test", "Code Club", "ACTIVE");
        asAdmin().removeVendor(remove(vendor, "Code Club"));
        double removes = count();

        Vendor again = asAdmin().removeVendor(remove(vendor, "Code Club"));

        assertThat(again.getChanged()).isFalse();
        assertThat(again.getStatus()).isEqualTo(AccountStatus.REMOVED);
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox", Long.class)).isEqualTo(1);
        assertThat(sql.queryForObject("SELECT count(*) FROM action_log", Long.class)).isEqualTo(1);
        assertThat(sql.queryForObject("SELECT version FROM users WHERE id = ?", Long.class, vendor)).isEqualTo(1);
        assertThat(count()).isEqualTo(removes);
    }

    @Test
    @ApiTest("AccountService/RemoveVendor")
    void twoRemovesAtOnceChangeItOnce() throws Exception {
        UUID vendor = vendor("code.club@example.test", "Code Club", "ACTIVE");
        CountDownLatch start = new CountDownLatch(1);
        var first = CompletableFuture.supplyAsync(() -> afterLatch(start, vendor));
        var second = CompletableFuture.supplyAsync(() -> afterLatch(start, vendor));
        start.countDown();

        boolean one = first.get(30, TimeUnit.SECONDS).getChanged();
        boolean two = second.get(30, TimeUnit.SECONDS).getChanged();

        assertThat(one ^ two).as("exactly one call changed it").isTrue();
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox", Long.class)).isEqualTo(1);
        assertThat(sql.queryForObject("SELECT count(*) FROM action_log", Long.class)).isEqualTo(1);
    }

    // ── a rename at the same moment (the row lock) ───────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/RemoveVendor")
    @ApiTest("AccountService/RenameVendor")
    void aRenameThatCameFirstMakesTheTypedNameWrongAndARenameAfterFindsTheVendorGone() {
        UUID renamedFirst = vendor("first@example.test", "First Club", "ACTIVE");
        asAdmin().renameVendor(RenameVendorRequest.newBuilder().setAccountId(renamedFirst.toString())
                .setNewName("Renamed Club").build());
        assertThat(error(() -> asAdmin().removeVendor(remove(renamedFirst, "First Club"))).code())
                .isEqualTo(ErrorCode.NAME_CONFIRMATION_MISMATCH);

        UUID removedFirst = vendor("second@example.test", "Second Club", "ACTIVE");
        asAdmin().removeVendor(remove(removedFirst, "Second Club"));
        assertThat(error(() -> asAdmin().renameVendor(RenameVendorRequest.newBuilder()
                .setAccountId(removedFirst.toString()).setNewName("Late Club").build())).code())
                .isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(sql.queryForObject("SELECT vendor_name FROM users WHERE id = ?", String.class, removedFirst))
                .isEqualTo("Second Club");
    }

    // ── the target ───────────────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/RemoveVendor")
    void aCustomerTheAdminOrAnUnknownIdIsNotFoundAndABadIdIsFieldInvalid() {
        UUID customer = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name) "
                + "VALUES (?, 'CUSTOMER', 'ACTIVE', ?, 'ann_lee', 'Ann', 'Lee')", customer, "ann@example.test");

        for (UUID id : new UUID[] {customer, admin, Ids.newId()}) {
            assertThat(error(() -> asAdmin().removeVendor(remove(id, "Ann"))).code()).isEqualTo(ErrorCode.NOT_FOUND);
        }
        SpartaException bad = error(() -> asAdmin().removeVendor(RemoveVendorRequest.newBuilder()
                .setAccountId("not-an-id").setTypedName("Code Club").build()));
        assertThat(bad.code()).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(bad.field()).isEqualTo("accountId");
        assertThat(sql.queryForObject("SELECT status FROM users WHERE id = ?", String.class, customer))
                .isEqualTo("ACTIVE");
    }

    // ── who may call ──────────────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/RemoveVendor")
    @AccessTest(value = "Mutation.removeVendor", role = "CUSTOMER")
    @AccessTest(value = "Mutation.removeVendor", role = "VENDOR")
    void aCustomerOrVendorIsForbidden() {
        UUID vendor = vendor("code.club@example.test", "Code Club", "ACTIVE");

        for (String role : new String[] {"CUSTOMER", "VENDOR"}) {
            assertThat(error(() -> as(vendor, role).removeVendor(remove(vendor, "Code Club"))).code())
                    .isEqualTo(ErrorCode.FORBIDDEN);
        }
        assertThat(sql.queryForObject("SELECT status FROM users WHERE id = ?", String.class, vendor))
                .isEqualTo("ACTIVE");
    }

    @Test
    @ApiTest("AccountService/RemoveVendor")
    @AccessTest(value = "Mutation.removeVendor", role = AccessTest.NO_TOKEN)
    void withoutAUserIsUnauthenticated() {
        UUID vendor = vendor("code.club@example.test", "Code Club", "ACTIVE");

        assertThat(error(() -> AccountServiceGrpc.newBlockingStub(channel).removeVendor(remove(vendor, "Code Club")))
                .code()).isEqualTo(ErrorCode.UNAUTHENTICATED);
    }

    @Test
    void theRemovalIsLoggedWithIdsOnly(CapturedOutput output) {
        UUID vendor = vendor("code.club@example.test", "Code Club", "ACTIVE");

        asAdmin().removeVendor(remove(vendor, "Code Club"));

        assertThat(output.getAll()).contains("vendor.removed").contains(vendor.toString())
                .doesNotContain("code.club@example.test");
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

    private Vendor afterLatch(CountDownLatch start, UUID vendor) {
        try {
            start.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return asAdmin().removeVendor(remove(vendor, "Code Club"));
    }

    private static RemoveVendorRequest remove(UUID id, String typed) {
        return RemoveVendorRequest.newBuilder().setAccountId(id.toString()).setTypedName(typed).build();
    }

    private static CreateVendorRequest create(String name, String email) {
        return CreateVendorRequest.newBuilder().setIdempotencyKey(Ids.newId().toString()).setVendorName(name)
                .setEmail(email).build();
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

    private int refresh(String refreshToken) {
        return given().port(port).contentType("application/json")
                .body(Map.of("refreshToken", refreshToken, "active", true)).post("/v1/auth/refresh").statusCode();
    }

    private double count() {
        var counter = meters.find(AccountStatusService.METRIC).tag("action", "remove").counter();
        return counter == null ? 0 : counter.count();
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
}
