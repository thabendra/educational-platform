package com.sparta.account.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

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

import com.google.protobuf.Descriptors.FieldDescriptor;
import com.sparta.account.jwt.TestKeys;
import com.sparta.account.signup.TestRedis;
import com.sparta.contracts.account.v1.AccountServiceGrpc;
import com.sparta.contracts.account.v1.AccountStatus;
import com.sparta.contracts.account.v1.Customer;
import com.sparta.contracts.account.v1.InviteStatus;
import com.sparta.contracts.account.v1.ListAccountsRequest;
import com.sparta.contracts.account.v1.ListCustomersResponse;
import com.sparta.contracts.account.v1.ListVendorsResponse;
import com.sparta.contracts.account.v1.Vendor;
import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.contracts.common.v1.OffsetPageInfo;
import com.sparta.contracts.common.v1.OffsetPageRequest;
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

/**
 * ListCustomers, GetCustomer and ListVendors (GraphQL customers, customer, vendors) on a whole Account with PostgreSQL
 * (ACC-13 AC-1 to AC-7, the arguments, the access tests per role): the real gRPC server with the platform's
 * interceptors and error handler, reached in memory, called as GraphQL calls for the Super Admin.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + AdminListApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class AdminListApiTest {

    static final String SERVER = "account-admin-list-test";
    static final Instant T = Instant.now().truncatedTo(ChronoUnit.MILLIS).minus(Duration.ofDays(30));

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

    ManagedChannel channel;
    final UUID admin = UUID.randomUUID();

    @BeforeEach
    void connect() {
        sql.update("DELETE FROM vendor_invites");
        sql.update("DELETE FROM outbox");
        sql.update("DELETE FROM users");
        channel = InProcessChannelBuilder.forName(SERVER).build();
    }

    @AfterEach
    void disconnect() {
        channel.shutdownNow();
    }

    // ── AC-1: 10,000 customers, pages of 20 ─────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/ListCustomers")
    @ApiTest("Query.customers")
    @AccessTest(value = "Query.customers", role = "SUPER_ADMIN")
    void ac1_page1AndPage500Of10000Customers_20RowsNewestFirst_totalsRight_eachUnderTwoSeconds() {
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name, created_at) "
                + "SELECT gen_random_uuid(), 'CUSTOMER', 'ACTIVE', 'user' || n || '@example.test', 'user_' || n, "
                + "'First' || n, 'Last' || n, now() - (n || ' minutes')::interval FROM generate_series(1, 10000) n");
        sql.execute("ANALYZE users");
        asAdmin().listCustomers(list("", AccountStatus.ACCOUNT_STATUS_UNSPECIFIED, 0, 0));   // warm-up

        ListCustomersResponse first = timed(() -> asAdmin().listCustomers(
                list("", AccountStatus.ACCOUNT_STATUS_UNSPECIFIED, 1, 20)));
        ListCustomersResponse last = timed(() -> asAdmin().listCustomers(
                list("", AccountStatus.ACCOUNT_STATUS_UNSPECIFIED, 500, 20)));

        assertThat(first.getItemsList()).hasSize(20).first().extracting(Customer::getUsername).isEqualTo("user_1");
        assertThat(last.getItemsList()).hasSize(20).last().extracting(Customer::getUsername).isEqualTo("user_10000");
        assertThat(first.getPageInfo()).isEqualTo(OffsetPageInfo.newBuilder().setPage(1).setPageSize(20)
                .setTotalItems(10_000).setTotalPages(500).build());
        assertThat(last.getPageInfo().getPage()).isEqualTo(500);
    }

    @Test
    @ApiTest("AccountService/ListCustomers")
    void unsetPagingIsPageOneOfTheSetting_aSizeAbove100Is100_aPagePastTheLastIsEmpty() {
        for (int i = 0; i < 3; i++) {
            customer("user_" + i, "First", "Last" + i, "ACTIVE", i);
        }

        assertThat(asAdmin().listCustomers(list("", AccountStatus.ACCOUNT_STATUS_UNSPECIFIED, 0, 0)).getPageInfo())
                .isEqualTo(info(1, 20, 3, 1));
        assertThat(asAdmin().listCustomers(list("", AccountStatus.ACCOUNT_STATUS_UNSPECIFIED, 1, 500)).getPageInfo())
                .isEqualTo(info(1, 100, 3, 1));
        ListCustomersResponse past = asAdmin().listCustomers(list("", AccountStatus.ACCOUNT_STATUS_UNSPECIFIED, 3, 2));
        assertThat(past.getItemsList()).isEmpty();
        assertThat(past.getPageInfo()).isEqualTo(info(3, 2, 3, 2));
        assertThat(asAdmin().listCustomers(ListAccountsRequest.getDefaultInstance()).getItemsCount()).isEqualTo(3);
    }

    @Test
    void noCustomersIsZeroPages() {
        assertThat(asAdmin().listCustomers(ListAccountsRequest.getDefaultInstance()).getPageInfo())
                .isEqualTo(info(1, 20, 0, 0));
    }

    // ── AC-2: search and status ─────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/ListCustomers")
    @ApiTest("Query.customers")
    void ac2_johnIsFoundByJohAndJOH_andSuspendedShowsOnlySuspendedOnes() {
        UUID john = customer("jsmith", "John", "Smith", "ACTIVE", 0);
        UUID held = customer("held_h", "Hal", "Held", "SUSPENDED", 1);
        customer("ann_a", "Ann", "Able", "ACTIVE", 2);

        assertThat(ids(asAdmin().listCustomers(list("joh", AccountStatus.ACCOUNT_STATUS_UNSPECIFIED, 1, 20))))
                .containsExactly(john.toString());
        assertThat(ids(asAdmin().listCustomers(list("  JOH ", AccountStatus.ACCOUNT_STATUS_UNSPECIFIED, 1, 20))))
                .containsExactly(john.toString());
        assertThat(ids(asAdmin().listCustomers(list("", AccountStatus.SUSPENDED, 1, 20))))
                .containsExactly(held.toString());
    }

    @Test
    @ApiTest("AccountService/ListCustomers")
    void ac6_aPercentSearchFindsOnlyNamesWithAPercent() {
        UUID percent = customer("ann_a", "100%", "Able", "ACTIVE", 0);
        customer("ben_b", "Ben", "Baker", "ACTIVE", 1);

        assertThat(ids(asAdmin().listCustomers(list("%", AccountStatus.ACCOUNT_STATUS_UNSPECIFIED, 1, 20))))
                .containsExactly(percent.toString());
    }

    @Test
    @ApiTest("AccountService/ListCustomers")
    @ApiTest("AccountService/ListVendors")
    void wrongArgumentsAreFieldInvalidNamingTheArgument() {
        ListAccountsRequest any = ListAccountsRequest.getDefaultInstance();

        assertInvalid(() -> asAdmin().listCustomers(list("", AccountStatus.REMOVED, 1, 20)), "status");
        assertInvalid(() -> asAdmin().listCustomers(list("", AccountStatus.INVITED, 1, 20)), "status");
        assertInvalid(() -> asAdmin().listCustomers(any.toBuilder().setStatusValue(99).build()), "status");
        assertInvalid(() -> asAdmin().listVendors(any.toBuilder().setStatusValue(99).build()), "status");
        assertInvalid(() -> asAdmin().listCustomers(list("a".repeat(101), AccountStatus.ACCOUNT_STATUS_UNSPECIFIED,
                1, 20)), "search");
        assertInvalid(() -> asAdmin().listVendors(list("jo\th", AccountStatus.ACCOUNT_STATUS_UNSPECIFIED, 1, 20)),
                "search");
        assertInvalid(() -> asAdmin().listCustomers(list("", AccountStatus.ACCOUNT_STATUS_UNSPECIFIED, -1, 20)),
                "page");
        assertInvalid(() -> asAdmin().listVendors(list("", AccountStatus.ACCOUNT_STATUS_UNSPECIFIED, 1, -5)),
                "pageSize");
    }

    // ── AC-3: one customer, profile and status only ─────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/GetCustomer")
    @ApiTest("Query.customer")
    @AccessTest(value = "Query.customer", role = "SUPER_ADMIN")
    void ac3_oneCustomerIsProfileStatusAndDatesOnly() {
        UUID ann = customer("ann_a", "Ann", "Able", "SUSPENDED", 0);
        Instant login = T.plus(Duration.ofDays(2));
        Instant suspended = T.plus(Duration.ofDays(3));
        sql.update("UPDATE users SET last_login_at = ?, suspension_reason = 'spam', suspended_at = ?, "
                + "password_hash = 'argon2-secret', version = version + 1 WHERE id = ?", Timestamp.from(login),
                Timestamp.from(suspended), ann);

        Customer customer = asAdmin().getCustomer(IdRequest.newBuilder().setId(ann.toString()).build());

        assertThat(customer).isEqualTo(Customer.newBuilder().setId(ann.toString()).setFirstName("Ann")
                .setLastName("Able").setUsername("ann_a").setEmail(email(ann)).setStatus(AccountStatus.SUSPENDED)
                .setSignedUpAt(timestamp(T)).setLastLoginAt(timestamp(login)).setSuspensionReason("spam")
                .setSuspendedAt(timestamp(suspended)).build());
        assertThat(Customer.getDescriptor().getFields()).extracting(FieldDescriptor::getName).containsExactly("id",
                "first_name", "last_name", "username", "email", "status", "signed_up_at", "last_login_at",
                "suspension_reason", "suspended_at");
        assertThat(customer.toByteString().toStringUtf8()).doesNotContain("argon2");
    }

    @Test
    @ApiTest("AccountService/GetCustomer")
    void aRemovedCustomerAVendorOrAnUnknownIdIsNotFound_aBadIdIsFieldInvalid() {
        UUID gone = customer("gone_g", "Gone", "User", "REMOVED", 0);
        UUID vendor = vendor("Kim Films", "ACTIVE", 1);

        for (UUID id : new UUID[] {gone, vendor, UUID.randomUUID()}) {
            SpartaException e = error(() -> asAdmin().getCustomer(IdRequest.newBuilder().setId(id.toString()).build()));
            assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
        }
        assertInvalid(() -> asAdmin().getCustomer(IdRequest.newBuilder().setId("not-a-uuid").build()), "id");
        assertInvalid(() -> asAdmin().getCustomer(IdRequest.getDefaultInstance()), "id");
    }

    // ── AC-4 and AC-7: vendors ──────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/ListVendors")
    @ApiTest("Query.vendors")
    @AccessTest(value = "Query.vendors", role = "SUPER_ADMIN")
    void ac4_aRemovedVendorIsOnlyInTheRemovedList() {
        UUID active = vendor("Kim Films", "ACTIVE", 0);
        UUID removed = vendor("Gone Films", "REMOVED", 1);

        assertThat(vendorIds(asAdmin().listVendors(list("", AccountStatus.ACCOUNT_STATUS_UNSPECIFIED, 1, 20))))
                .containsExactly(active.toString());
        assertThat(vendorIds(asAdmin().listVendors(list("", AccountStatus.REMOVED, 1, 20))))
                .containsExactly(removed.toString());
    }

    @Test
    @ApiTest("AccountService/ListVendors")
    void ac7_theSuspendedVendorsReasonAndTime_andAnInviteSent49HoursAgoIsExpired() {
        UUID suspended = vendor("Kim Films", "SUSPENDED", 0);
        Instant at = T.plus(Duration.ofDays(1));
        sql.update("UPDATE users SET suspension_reason = 'copyright', suspended_at = ?, version = version + 1 "
                + "WHERE id = ?", Timestamp.from(at), suspended);
        UUID invited = vendor("New Films", "INVITED", 1);
        Instant sent = Instant.now().minus(Duration.ofHours(49));
        sql.update("INSERT INTO vendor_invites (id, user_id, token_hash, status, expires_at, created_at) "
                + "VALUES (?, ?, ?, 'SENT', ?, ?)", Ids.newId(), invited,
                (UUID.randomUUID() + "" + UUID.randomUUID()).replace("-", ""),
                Timestamp.from(sent.plus(Duration.ofHours(48))), Timestamp.from(sent));

        ListVendorsResponse reply = asAdmin().listVendors(ListAccountsRequest.getDefaultInstance());

        assertThat(reply.getItemsList()).containsExactly(
                Vendor.newBuilder().setId(invited.toString()).setVendorName("New Films").setEmail(email(invited))
                        .setStatus(AccountStatus.INVITED).setCreatedAt(timestamp(T.plus(Duration.ofDays(1))))
                        .setInviteStatus(InviteStatus.EXPIRED).build(),
                Vendor.newBuilder().setId(suspended.toString()).setVendorName("Kim Films").setEmail(email(suspended))
                        .setStatus(AccountStatus.SUSPENDED).setCreatedAt(timestamp(T)).setSuspensionReason("copyright")
                        .setSuspendedAt(timestamp(at)).build());
        assertThat(reply.getPageInfo()).isEqualTo(info(1, 20, 2, 1));
    }

    // ── AC-5 and the access tests ───────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/ListCustomers")
    @ApiTest("AccountService/GetCustomer")
    @ApiTest("AccountService/ListVendors")
    @AccessTest(value = "Query.customers", role = "CUSTOMER")
    @AccessTest(value = "Query.customer", role = "CUSTOMER")
    @AccessTest(value = "Query.vendors", role = "CUSTOMER")
    void ac5_aCustomerIsForbidden() {
        assertEveryMethod(as(UUID.randomUUID(), "CUSTOMER"), Status.Code.PERMISSION_DENIED, ErrorCode.FORBIDDEN);
    }

    @Test
    @AccessTest(value = "Query.customers", role = "VENDOR")
    @AccessTest(value = "Query.customer", role = "VENDOR")
    @AccessTest(value = "Query.vendors", role = "VENDOR")
    void aVendorIsForbidden() {
        assertEveryMethod(as(UUID.randomUUID(), "VENDOR"), Status.Code.PERMISSION_DENIED, ErrorCode.FORBIDDEN);
    }

    @Test
    @AccessTest(value = "Query.customers", role = AccessTest.NO_TOKEN)
    @AccessTest(value = "Query.customer", role = AccessTest.NO_TOKEN)
    @AccessTest(value = "Query.vendors", role = AccessTest.NO_TOKEN)
    void withoutAUserIsUnauthenticated() {
        assertEveryMethod(AccountServiceGrpc.newBlockingStub(channel), Status.Code.UNAUTHENTICATED,
                ErrorCode.UNAUTHENTICATED);
    }

    @Test
    void theRoleIsCheckedBeforeTheArguments() {
        SpartaException e = error(() -> as(UUID.randomUUID(), "CUSTOMER").getCustomer(IdRequest.getDefaultInstance()));
        assertThat(e.code()).isEqualTo(ErrorCode.FORBIDDEN);
    }

    // ── never in logs ───────────────────────────────────────────────────────────────────────────────

    @Test
    void neitherTheSearchNorAnEmailIsLogged(CapturedOutput output) {
        UUID ann = customer("ann_a", "Ann", "Able", "ACTIVE", 0);

        asAdmin().listCustomers(list("secret-term-xyz", AccountStatus.ACCOUNT_STATUS_UNSPECIFIED, 1, 20));
        asAdmin().listCustomers(list("ann", AccountStatus.ACCOUNT_STATUS_UNSPECIFIED, 1, 20));
        error(() -> asAdmin().listCustomers(list("secret-term-xyz", AccountStatus.REMOVED, 1, 20)));

        assertThat(output.getAll()).doesNotContain("secret-term-xyz").doesNotContain(email(ann));
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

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

    private void assertEveryMethod(AccountServiceGrpc.AccountServiceBlockingStub stub, Status.Code status,
            ErrorCode code) {
        UUID ann = customer("ann_a", "Ann", "Able", "ACTIVE", 0);
        Consumer<Runnable> refused = call -> {
            StatusRuntimeException e = catchThrowableOfType(StatusRuntimeException.class, call::run);
            assertThat(e.getStatus().getCode()).isEqualTo(status);
            assertThat(GrpcErrorMapper.toException(e).code()).isEqualTo(code);
        };
        refused.accept(() -> stub.listCustomers(ListAccountsRequest.getDefaultInstance()));
        refused.accept(() -> stub.getCustomer(IdRequest.newBuilder().setId(ann.toString()).build()));
        refused.accept(() -> stub.listVendors(ListAccountsRequest.getDefaultInstance()));
    }

    private static ListAccountsRequest list(String search, AccountStatus status, int page, int pageSize) {
        return ListAccountsRequest.newBuilder().setSearch(search).setStatus(status)
                .setPage(OffsetPageRequest.newBuilder().setPage(page).setPageSize(pageSize)).build();
    }

    private static OffsetPageInfo info(int page, int size, int total, int pages) {
        return OffsetPageInfo.newBuilder().setPage(page).setPageSize(size).setTotalItems(total).setTotalPages(pages)
                .build();
    }

    private static List<String> ids(ListCustomersResponse reply) {
        return reply.getItemsList().stream().map(Customer::getId).toList();
    }

    private static List<String> vendorIds(ListVendorsResponse reply) {
        return reply.getItemsList().stream().map(Vendor::getId).toList();
    }

    private static <T> T timed(Supplier<T> call) {
        long start = System.nanoTime();
        T reply = call.get();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
        return reply;
    }

    private static SpartaException error(Runnable call) {
        StatusRuntimeException e = catchThrowableOfType(StatusRuntimeException.class, call::run);
        return GrpcErrorMapper.toException(e);
    }

    private static void assertInvalid(Runnable call, String field) {
        SpartaException e = error(call);
        assertThat(e.code()).as(field).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(e.field()).isEqualTo(field);
    }

    private static com.google.protobuf.Timestamp timestamp(Instant time) {
        return com.google.protobuf.Timestamp.newBuilder().setSeconds(time.getEpochSecond()).setNanos(time.getNano())
                .build();
    }

    private static String email(UUID id) {
        return id.toString().substring(24) + "@example.test";
    }

    private UUID customer(String username, String first, String last, String status, int days) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name, created_at) "
                + "VALUES (?, 'CUSTOMER', ?, ?, ?, ?, ?, ?)", id, status, email(id), username, first, last,
                Timestamp.from(T.plus(Duration.ofDays(days))));
        return id;
    }

    private UUID vendor(String vendorName, String status, int days) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, vendor_name, created_at) "
                + "VALUES (?, 'VENDOR', ?, ?, ?, ?)", id, status, email(id), vendorName,
                Timestamp.from(T.plus(Duration.ofDays(days))));
        return id;
    }
}
