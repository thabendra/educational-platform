package com.sparta.account.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.account.jwt.TestKeys;
import com.sparta.account.signup.TestRedis;
import com.sparta.contracts.account.v1.AccountServiceGrpc;
import com.sparta.contracts.account.v1.AdminHome;
import com.sparta.contracts.common.v1.Empty;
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
 * GetAdminHome (GraphQL adminHome) on a whole Account with PostgreSQL (ACC-20 AC-4, which accounts and items count,
 * the access tests per role): the real gRPC server with the platform's interceptors and error handler, in memory.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + AdminHomeApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
class AdminHomeApiTest {

    static final String SERVER = "account-admin-home-test";
    static final Duration AC4_BUDGET = Duration.ofSeconds(2);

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
    void empty() {
        sql.update("DELETE FROM feedback");
        sql.update("DELETE FROM outbox");
        sql.update("DELETE FROM action_log");
        sql.update("DELETE FROM vendor_invites");
        sql.update("DELETE FROM users");
        channel = InProcessChannelBuilder.forName(SERVER).build();
    }

    @AfterEach
    void disconnect() {
        channel.shutdownNow();
    }

    // ── AC-4: 10,000 customers, 500 vendors, 3 new items ─────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/GetAdminHome")
    @ApiTest("Query.adminHome")
    @AccessTest(value = "Query.adminHome", role = "SUPER_ADMIN")
    void ac4_10000Customers500Vendors3NewItems_within2Seconds() {
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name) "
                + "SELECT gen_random_uuid(), 'CUSTOMER', 'ACTIVE', 'user' || n || '@example.test', 'user_' || n, "
                + "'First', 'Last' FROM generate_series(1, 10000) n");
        sql.update("INSERT INTO users (id, role, status, email, vendor_name) "
                + "SELECT gen_random_uuid(), 'VENDOR', 'ACTIVE', 'vendor' || n || '@example.test', 'Vendor ' || n "
                + "FROM generate_series(1, 500) n");
        UUID customer = sql.queryForObject("SELECT id FROM users WHERE username = 'user_1'", UUID.class);
        for (int i = 0; i < 3; i++) {
            feedback(customer, "NEW");
        }
        sql.execute("ANALYZE users");
        sql.execute("ANALYZE feedback");
        asAdmin().getAdminHome(Empty.getDefaultInstance());   // warm-up

        long started = System.nanoTime();
        AdminHome home = asAdmin().getAdminHome(Empty.getDefaultInstance());
        Duration took = Duration.ofNanos(System.nanoTime() - started);

        assertThat(home).isEqualTo(AdminHome.newBuilder().setCustomerCount(10_000).setVendorCount(500)
                .setNewFeedbackCount(3).build());
        assertThat(took).isLessThanOrEqualTo(AC4_BUDGET);
    }

    @Test
    @ApiTest("AccountService/GetAdminHome")
    void removedAccountsTheSuperAdminAndReviewedItemsDoNotCount_suspendedAndInvitedDo() {
        UUID active = customer("ACTIVE");
        customer("SUSPENDED");
        vendor("ACTIVE");
        vendor("SUSPENDED");
        vendor("INVITED");
        vendor("REMOVED");
        sql.update("INSERT INTO users (id, role, status, email) "
                + "VALUES (?, 'SUPER_ADMIN', 'ACTIVE', 'admin@example.test')", Ids.newId());
        feedback(active, "NEW");
        feedback(active, "REVIEWED");

        AdminHome home = asAdmin().getAdminHome(Empty.getDefaultInstance());

        assertThat(home).isEqualTo(AdminHome.newBuilder().setCustomerCount(2).setVendorCount(3)
                .setNewFeedbackCount(1).build());
    }

    @Test
    @ApiTest("AccountService/GetAdminHome")
    void nothingYetIsThreeZeros() {
        assertThat(asAdmin().getAdminHome(Empty.getDefaultInstance())).isEqualTo(AdminHome.getDefaultInstance());
    }

    // ── Access: the Super Admin only ─────────────────────────────────────────────────────────────────

    @Test
    @AccessTest(value = "Query.adminHome", role = "CUSTOMER")
    @AccessTest(value = "Query.adminHome", role = "VENDOR")
    void aCustomerOrAVendorIsForbidden() {
        for (String role : new String[] {"CUSTOMER", "VENDOR"}) {
            AccountServiceGrpc.AccountServiceBlockingStub caller = as(Ids.newId(), role);
            assertThat(error(() -> caller.getAdminHome(Empty.getDefaultInstance())).code()).as(role)
                    .isEqualTo(ErrorCode.FORBIDDEN);
        }
    }

    @Test
    @AccessTest(value = "Query.adminHome", role = AccessTest.NO_TOKEN)
    void noUserIsUnauthenticated() {
        assertThat(error(() -> AccountServiceGrpc.newBlockingStub(channel).getAdminHome(Empty.getDefaultInstance()))
                .code()).isEqualTo(ErrorCode.UNAUTHENTICATED);
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────

    private UUID customer(String status) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name) "
                + "VALUES (?, 'CUSTOMER', ?, ?, ?, 'First', 'Last')", id, status, id + "@example.test",
                "u_" + id.toString().substring(24));   // the random end of the UUIDv7: 12 characters
        return id;
    }

    private void vendor(String status) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, vendor_name) VALUES (?, 'VENDOR', ?, ?, ?)", id,
                status, id + "@example.test", "Vendor " + id);
    }

    private void feedback(UUID customer, String status) {
        sql.update("INSERT INTO feedback (id, customer_id, client_request_id, type, category, severity, title, "
                + "description, status) VALUES (?, ?, ?, 'PROBLEM', 'UPLOAD', 'HIGH', 'Upload stops', "
                + "'The upload stops at 90 percent every time.', ?)", Ids.newId(), customer, Ids.newId(), status);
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
