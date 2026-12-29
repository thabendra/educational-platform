package com.sparta.account.vendor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Timestamp;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sparta.account.admin.AccountStatusService;
import com.sparta.account.jwt.TestKeys;
import com.sparta.account.signup.TestRedis;
import com.sparta.contracts.account.v1.AccountServiceGrpc;
import com.sparta.contracts.account.v1.AccountStatus;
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
 * AccountService/RenameVendor (GraphQL renameVendor) on a whole Account with PostgreSQL (ACC-16 AC-1, AC-2, AC-5, the
 * event against events.yaml, the field rules, the access tests per role).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + RenameVendorApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class RenameVendorApiTest {

    static final String SERVER = "account-rename-vendor-test";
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

    @Autowired
    JdbcTemplate sql;

    @Autowired
    MeterRegistry meters;

    ManagedChannel channel;
    UUID admin;

    @BeforeEach
    void connect() {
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

    // ── AC-1: renamed, announced with the new version, logged with both names ────────────────────────

    @Test
    @ApiTest("AccountService/RenameVendor")
    @ApiTest("Mutation.renameVendor")
    @AccessTest(value = "Mutation.renameVendor", role = "SUPER_ADMIN")
    void ac1_aRenameSavesTheNameAnnouncesItAndLogsTheOldAndTheNewName() throws Exception {
        UUID vendor = vendor("Code Club", "ACTIVE");
        double renames = count();

        Vendor reply = asAdmin().renameVendor(rename(vendor, "  Physics Lab "));

        assertThat(reply.getChanged()).isTrue();
        assertThat(reply.getVendorName()).isEqualTo("Physics Lab");
        assertThat(reply.getStatus()).isEqualTo(AccountStatus.ACTIVE);
        assertThat(sql.queryForMap("SELECT vendor_name, version FROM users WHERE id = ?", vendor))
                .containsEntry("vendor_name", "Physics Lab").containsEntry("version", 1L);
        Map<String, Object> event = sql.queryForMap("SELECT * FROM outbox");
        assertThat(event).containsEntry("type", "account.renamed").containsEntry("aggregate_id", vendor)
                .containsEntry("aggregate_version", 1L);   // the copies keep the newest version (PLT-06)
        EventContract.assertValid("account.renamed", envelope(event));
        assertThat(JSON.readTree(event.get("payload").toString())).isEqualTo(JSON.readTree("{\"userId\":\"" + vendor
                + "\",\"username\":null,\"firstName\":null,\"lastName\":null,\"vendorName\":\"Physics Lab\","
                + "\"role\":\"VENDOR\"}"));
        assertThat(sql.queryForMap("SELECT actor_id, target_role, action, details ->> 'oldName' AS old, "
                + "details ->> 'newName' AS new FROM action_log")).containsEntry("actor_id", admin)
                .containsEntry("target_role", "VENDOR").containsEntry("action", "RENAME_VENDOR")
                .containsEntry("old", "Code Club").containsEntry("new", "Physics Lab");
        assertThat(count()).isEqualTo(renames + 1);
    }

    @Test
    @ApiTest("AccountService/RenameVendor")
    void aNewCaseOfTheSameNameIsARenameAndASuspendedOrInvitedVendorMayBeRenamed() {
        UUID suspended = vendor("code club", "SUSPENDED");
        UUID invited = vendor("Invited Club", "INVITED");

        assertThat(asAdmin().renameVendor(rename(suspended, "Code Club")).getChanged()).isTrue();
        Vendor reply = asAdmin().renameVendor(rename(invited, "Welcome Club"));

        assertThat(reply.getChanged()).isTrue();
        assertThat(reply.getStatus()).isEqualTo(AccountStatus.INVITED);
        assertThat(sql.queryForList("SELECT vendor_name FROM users WHERE role = 'VENDOR' ORDER BY vendor_name",
                String.class)).containsExactly("Code Club", "Welcome Club");
    }

    // ── AC-2: a removed vendor's name is still taken, in any case ────────────────────────────────────

    @Test
    @ApiTest("AccountService/RenameVendor")
    void ac2_aNameUsedByARemovedVendorIsTakenInAnyCase() {
        vendor("Old Films", "REMOVED");
        vendor("Live Films", "ACTIVE");
        UUID vendor = vendor("My Club", "ACTIVE");

        for (String taken : new String[] {"old films", "LIVE FILMS"}) {
            SpartaException e = error(() -> asAdmin().renameVendor(rename(vendor, taken)));
            assertThat(e.code()).isEqualTo(ErrorCode.VENDOR_NAME_TAKEN);
            assertThat(e.field()).isEqualTo("newName");
        }
        assertThat(sql.queryForObject("SELECT vendor_name FROM users WHERE id = ?", String.class, vendor))
                .isEqualTo("My Club");
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox", Long.class)).isZero();
        assertThat(sql.queryForObject("SELECT count(*) FROM action_log", Long.class)).isZero();
    }

    // ── AC-5: the same name → changed false, nothing written ─────────────────────────────────────────

    @Test
    @ApiTest("AccountService/RenameVendor")
    void ac5_theSameNameIsNoChangeNoLogAndNoEvent() {
        UUID vendor = vendor("Code Club", "ACTIVE");
        double renames = count();

        Vendor reply = asAdmin().renameVendor(rename(vendor, " Code Club  "));

        assertThat(reply.getChanged()).isFalse();
        assertThat(reply.getVendorName()).isEqualTo("Code Club");
        assertThat(sql.queryForObject("SELECT version FROM users WHERE id = ?", Long.class, vendor)).isZero();
        assertThat(sql.queryForObject("SELECT count(*) FROM outbox", Long.class)).isZero();
        assertThat(sql.queryForObject("SELECT count(*) FROM action_log", Long.class)).isZero();
        assertThat(count()).isEqualTo(renames);
    }

    // ── the fields and the target ────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/RenameVendor")
    void aNameOutside2To50CharactersIsFieldInvalidAndOnlyAVendorNotRemovedIsFound() {
        UUID vendor = vendor("Code Club", "ACTIVE");
        for (String name : new String[] {"", " ", "x", "x".repeat(51), "Code\nClub"}) {
            SpartaException e = error(() -> asAdmin().renameVendor(rename(vendor, name)));
            assertThat(e.code()).as(name).isEqualTo(ErrorCode.FIELD_INVALID);
            assertThat(e.field()).isEqualTo("newName");
        }
        SpartaException bad = error(() -> asAdmin().renameVendor(RenameVendorRequest.newBuilder()
                .setAccountId("not-an-id").setNewName("Good Club").build()));
        assertThat(bad.code()).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(bad.field()).isEqualTo("accountId");

        UUID removed = vendor("Gone Club", "REMOVED");
        UUID customer = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name) "
                + "VALUES (?, 'CUSTOMER', 'ACTIVE', ?, 'ann_lee', 'Ann', 'Lee')", customer, "ann@example.test");
        for (UUID id : new UUID[] {removed, customer, admin, Ids.newId()}) {
            assertThat(error(() -> asAdmin().renameVendor(rename(id, "Good Club"))).code())
                    .isEqualTo(ErrorCode.NOT_FOUND);
        }
    }

    // ── who may call ──────────────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/RenameVendor")
    @AccessTest(value = "Mutation.renameVendor", role = "CUSTOMER")
    @AccessTest(value = "Mutation.renameVendor", role = "VENDOR")
    void aCustomerOrVendorIsForbidden() {
        UUID vendor = vendor("Code Club", "ACTIVE");

        for (String role : new String[] {"CUSTOMER", "VENDOR"}) {
            assertThat(error(() -> as(vendor, role).renameVendor(rename(vendor, "Mine Now"))).code())
                    .isEqualTo(ErrorCode.FORBIDDEN);
        }
        assertThat(sql.queryForObject("SELECT vendor_name FROM users WHERE id = ?", String.class, vendor))
                .isEqualTo("Code Club");
    }

    @Test
    @ApiTest("AccountService/RenameVendor")
    @AccessTest(value = "Mutation.renameVendor", role = AccessTest.NO_TOKEN)
    void withoutAUserIsUnauthenticated() {
        UUID vendor = vendor("Code Club", "ACTIVE");

        assertThat(error(() -> AccountServiceGrpc.newBlockingStub(channel).renameVendor(rename(vendor, "Nobody")))
                .code()).isEqualTo(ErrorCode.UNAUTHENTICATED);
    }

    @Test
    void theRenameIsLoggedWithIdsOnly(CapturedOutput output) {
        UUID vendor = vendor("Code Club", "ACTIVE");

        asAdmin().renameVendor(rename(vendor, "Physics Lab"));

        assertThat(output.getAll()).contains("vendor.renamed").contains(vendor.toString()).contains(admin.toString())
                .doesNotContain("code.club@example.test");
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────

    private UUID vendor(String name, String status) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, vendor_name) VALUES (?, 'VENDOR', ?, ?, ?)", id, status,
                name.toLowerCase().replace(' ', '.') + "@example.test", name);
        return id;
    }

    private static RenameVendorRequest rename(UUID id, String name) {
        return RenameVendorRequest.newBuilder().setAccountId(id.toString()).setNewName(name).build();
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

    private double count() {
        var counter = meters.find(AccountStatusService.METRIC).tag("action", "rename").counter();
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
