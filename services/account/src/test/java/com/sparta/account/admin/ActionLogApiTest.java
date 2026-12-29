package com.sparta.account.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.List;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.account.admin.ActionLog.Action;
import com.sparta.account.jwt.TestKeys;
import com.sparta.account.signup.TestRedis;
import com.sparta.contracts.account.v1.AccountServiceGrpc;
import com.sparta.contracts.account.v1.ActionLogEntry;
import com.sparta.contracts.account.v1.ListActionLogRequest;
import com.sparta.contracts.account.v1.ListActionLogResponse;
import com.sparta.contracts.account.v1.ReactivateAccountRequest;
import com.sparta.contracts.account.v1.RemoveVendorRequest;
import com.sparta.contracts.account.v1.RenameVendorRequest;
import com.sparta.contracts.account.v1.SuspendAccountRequest;
import com.sparta.contracts.common.v1.OffsetPageRequest;
import com.sparta.contracts.common.v1.Role;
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
 * AccountService/ListActionLog (GraphQL actionLog) on a whole Account with PostgreSQL and Redis (ACC-18 AC-1 to AC-3,
 * the paging, the filter, the access tests per role). The entries come from the real actions (ACC-14, ACC-16,
 * ACC-17), but CREATE_VENDOR, which emails: that one is written with ActionLog as CreateVendor does.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + ActionLogApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class ActionLogApiTest {

    static final String SERVER = "account-action-log-test";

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
    ActionLog actions;

    @Autowired
    PlatformTransactionManager transactions;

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

    // ── AC-1: one customer's suspend and reactivate, newest first, with the reason and the time ───────

    @Test
    @ApiTest("AccountService/ListActionLog")
    @ApiTest("Query.actionLog")
    @AccessTest(value = "Query.actionLog", role = "SUPER_ADMIN")
    void ac1_aCustomersSuspendAndReactivateAreTwoEntriesNewestFirstWithTheReasonAndTheTime() {
        UUID mia = customer("mia_lee", "mia@example.test");
        UUID other = customer("tom_kay", "tom@example.test");
        suspend(mia, Role.CUSTOMER, "spam comments");
        suspend(other, Role.CUSTOMER, "someone else");
        asAdmin().reactivateAccount(ReactivateAccountRequest.newBuilder().setAccountId(mia.toString())
                .setExpectedRole(Role.CUSTOMER).build());

        ListActionLogResponse log = asAdmin().listActionLog(forTarget(mia.toString()));

        assertThat(log.getItemsList()).extracting(ActionLogEntry::getAction).containsExactly("REACTIVATE", "SUSPEND");
        ActionLogEntry reactivate = log.getItems(0);
        ActionLogEntry suspend = log.getItems(1);
        assertThat(reactivate.hasReason()).isFalse();
        assertThat(suspend.getReason()).isEqualTo("spam comments");
        assertThat(suspend.getTargetId()).isEqualTo(mia.toString());
        assertThat(suspend.getTargetName()).isEqualTo("mia_lee");
        assertThat(suspend.getActorName()).isEqualTo("Super Admin");
        assertThat(suspend.hasOldName()).isFalse();
        assertThat(suspend.getAt().getSeconds()).isLessThanOrEqualTo(reactivate.getAt().getSeconds());
        assertThat(suspend.getAt().getSeconds()).isPositive();
        assertThat(log.getPageInfo().getTotalItems()).isEqualTo(2);
        assertThat(log.getPageInfo().getPage()).isEqualTo(1);
        assertThat(log.getPageInfo().getPageSize()).isEqualTo(20);   // account.admin-list.page-size
        assertThat(log.getPageInfo().getTotalPages()).isEqualTo(1);
    }

    // ── AC-2: vendor actions with the names as they are now; only RENAME_VENDOR has oldName ─────────

    @Test
    @ApiTest("AccountService/ListActionLog")
    void ac2_vendorActionsShowTheCurrentNameAndOnlyTheRenameHasTheOldName() {
        UUID vendor = vendor("Code Club");
        new TransactionTemplate(transactions).executeWithoutResult(tx -> actions.add(admin, vendor,
                com.sparta.account.jwt.Role.VENDOR, Action.CREATE_VENDOR, null));
        asAdmin().renameVendor(RenameVendorRequest.newBuilder().setAccountId(vendor.toString())
                .setNewName("Physics Lab").build());
        suspend(vendor, Role.VENDOR, "copied films");
        asAdmin().removeVendor(RemoveVendorRequest.newBuilder().setAccountId(vendor.toString())
                .setTypedName("Physics Lab").build());
        UUID mia = customer("mia_lee", "mia@example.test");
        suspend(mia, Role.CUSTOMER, "spam comments");

        ListActionLogResponse log = asAdmin().listActionLog(ListActionLogRequest.getDefaultInstance());   // all

        assertThat(log.getItemsList()).extracting(ActionLogEntry::getAction)
                .containsExactly("SUSPEND", "REMOVE_VENDOR", "SUSPEND", "RENAME_VENDOR", "CREATE_VENDOR");
        List<ActionLogEntry> vendors = log.getItemsList().stream()
                .filter(entry -> entry.getTargetId().equals(vendor.toString())).toList();
        assertThat(vendors).hasSize(4).allSatisfy(entry -> assertThat(entry.getTargetName()).isEqualTo("Physics Lab"));
        assertThat(vendors).filteredOn(entry -> entry.getAction().equals("RENAME_VENDOR")).singleElement()
                .satisfies(entry -> assertThat(entry.getOldName()).isEqualTo("Code Club"));
        assertThat(log.getItemsList()).filteredOn(entry -> !entry.getAction().equals("RENAME_VENDOR"))
                .allSatisfy(entry -> assertThat(entry.hasOldName()).isFalse());
        assertThat(log.getItems(0).getTargetName()).isEqualTo("mia_lee");
        assertThat(log.getPageInfo().getTotalItems()).isEqualTo(5);
    }

    // ── paging and the filter ────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/ListActionLog")
    void thePagesAreNewestFirstAndAPagePastTheLastIsEmptyWithTheTotal() {
        UUID mia = customer("mia_lee", "mia@example.test");
        for (int i = 0; i < 3; i++) {
            suspend(mia, Role.CUSTOMER, "round " + i);
            asAdmin().reactivateAccount(ReactivateAccountRequest.newBuilder().setAccountId(mia.toString())
                    .setExpectedRole(Role.CUSTOMER).build());
        }

        ListActionLogResponse first = asAdmin().listActionLog(page("", 1, 4));
        ListActionLogResponse second = asAdmin().listActionLog(page("", 2, 4));
        ListActionLogResponse past = asAdmin().listActionLog(page("", 3, 4));
        ListActionLogResponse big = asAdmin().listActionLog(page("", 1, 500));

        assertThat(first.getItemsList()).hasSize(4);
        assertThat(second.getItemsList()).hasSize(2);
        assertThat(second.getItems(1).getReason()).isEqualTo("round 0");   // the oldest is last
        assertThat(first.getItems(1).getReason()).isEqualTo("round 2");
        assertThat(past.getItemsList()).isEmpty();
        assertThat(past.getPageInfo().getTotalItems()).isEqualTo(6);
        assertThat(first.getPageInfo().getTotalPages()).isEqualTo(2);
        assertThat(big.getPageInfo().getPageSize()).isEqualTo(100);   // at most 100
    }

    @Test
    @ApiTest("AccountService/ListActionLog")
    void anAccountWithoutActionsOrAnUnknownIdIsAnEmptyPage() {
        UUID quiet = customer("quiet_one", "quiet@example.test");
        suspend(customer("mia_lee", "mia@example.test"), Role.CUSTOMER, "spam comments");

        for (UUID id : new UUID[] {quiet, Ids.newId()}) {
            ListActionLogResponse log = asAdmin().listActionLog(forTarget(id.toString()));
            assertThat(log.getItemsList()).isEmpty();
            assertThat(log.getPageInfo().getTotalItems()).isZero();
        }
    }

    @Test
    @ApiTest("AccountService/ListActionLog")
    void aBadTargetIdPageOrPageSizeIsFieldInvalid() {
        SpartaException target = error(() -> asAdmin().listActionLog(forTarget("not-an-id")));
        SpartaException page = error(() -> asAdmin().listActionLog(page("", -1, 20)));
        SpartaException size = error(() -> asAdmin().listActionLog(page("", 1, -5)));

        assertThat(target.code()).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(target.field()).isEqualTo("targetId");
        assertThat(page.code()).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(page.field()).isEqualTo("page");
        assertThat(size.code()).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(size.field()).isEqualTo("pageSize");
    }

    // ── AC-3 and who may call ────────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/ListActionLog")
    @AccessTest(value = "Query.actionLog", role = "CUSTOMER")
    @AccessTest(value = "Query.actionLog", role = "VENDOR")
    void ac3_aCustomerOrVendorTokenIsForbidden() {
        UUID mia = customer("mia_lee", "mia@example.test");

        for (String role : new String[] {"CUSTOMER", "VENDOR"}) {
            assertThat(error(() -> as(mia, role).listActionLog(ListActionLogRequest.getDefaultInstance())).code())
                    .isEqualTo(ErrorCode.FORBIDDEN);
        }
    }

    @Test
    @ApiTest("AccountService/ListActionLog")
    @AccessTest(value = "Query.actionLog", role = AccessTest.NO_TOKEN)
    void withoutAUserIsUnauthenticated() {
        assertThat(error(() -> AccountServiceGrpc.newBlockingStub(channel)
                .listActionLog(ListActionLogRequest.getDefaultInstance())).code())
                .isEqualTo(ErrorCode.UNAUTHENTICATED);
    }

    @Test
    void aReadNeverLogsTheReasons(CapturedOutput output) {
        suspend(customer("mia_lee", "mia@example.test"), Role.CUSTOMER, "a private reason");

        asAdmin().listActionLog(ListActionLogRequest.getDefaultInstance());

        assertThat(output.getAll()).doesNotContain("a private reason");
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────

    private UUID customer(String username, String email) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name) "
                + "VALUES (?, 'CUSTOMER', 'ACTIVE', ?, ?, 'First', 'Last')", id, email, username);
        return id;
    }

    private UUID vendor(String name) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, vendor_name) VALUES (?, 'VENDOR', 'ACTIVE', ?, ?)", id,
                "vendor@example.test", name);
        return id;
    }

    private void suspend(UUID id, Role role, String reason) {
        asAdmin().suspendAccount(SuspendAccountRequest.newBuilder().setAccountId(id.toString()).setReason(reason)
                .setExpectedRole(role).build());
    }

    private static ListActionLogRequest forTarget(String id) {
        return ListActionLogRequest.newBuilder().setTargetId(id).build();
    }

    private static ListActionLogRequest page(String target, int page, int size) {
        return ListActionLogRequest.newBuilder().setTargetId(target)
                .setPage(OffsetPageRequest.newBuilder().setPage(page).setPageSize(size)).build();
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
}
