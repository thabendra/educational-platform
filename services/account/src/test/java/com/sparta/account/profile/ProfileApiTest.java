package com.sparta.account.profile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Timestamp;
import java.time.Instant;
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
import com.sparta.contracts.account.v1.Me;
import com.sparta.contracts.common.v1.Empty;
import com.sparta.contracts.common.v1.Role;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.GrpcErrorMapper;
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
 * AccountService/GetMe (GraphQL me and myProfile) on a whole Account with PostgreSQL (ACC-11 AC-1, FR-PF-06, the
 * access tests per role): the real gRPC server with the platform's interceptors and error handler, reached in memory.
 * The calls carry x-user-id and x-user-role as GraphQL sends them; "no token" is a call without them.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + ProfileApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
class ProfileApiTest {

    static final String SERVER = "account-profile-test";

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

    @BeforeEach
    void connect() {
        sql.update("DELETE FROM outbox");
        sql.update("DELETE FROM users");
        channel = InProcessChannelBuilder.forName(SERVER).build();
    }

    @AfterEach
    void disconnect() {
        channel.shutdownNow();
    }

    // ── AC-1 and FR-PF-06: Me by role ───────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/GetMe")
    @ApiTest("Query.me")
    @ApiTest("Query.myProfile")
    @AccessTest(value = "Query.me", role = "CUSTOMER")
    @AccessTest(value = "Query.myProfile", role = "CUSTOMER")
    void ac1_aCustomerReadsTheirNamesUsernameAndEmail() {
        UUID mia = insert("CUSTOMER", "ACTIVE", "mia_k", "Mia", "Kim", null, null);
        insert("CUSTOMER", "ACTIVE", "other_u", "Other", "User", null, null);

        Me me = as(mia, "CUSTOMER").getMe(Empty.getDefaultInstance());

        assertThat(me).isEqualTo(Me.newBuilder().setId(mia.toString()).setRole(Role.CUSTOMER).setUsername("mia_k")
                .setFirstName("Mia").setLastName("Kim").setEmail(email(mia)).build());
    }

    @Test
    @ApiTest("AccountService/GetMe")
    @AccessTest(value = "Query.me", role = "VENDOR")
    @AccessTest(value = "Query.myProfile", role = "VENDOR")
    void aVendorSeesTheChannelNameAndEmail_andWhetherTheRightsAreStillToAccept() {
        UUID fresh = insert("VENDOR", "ACTIVE", null, null, null, "Kim Films", null);
        UUID accepted = insert("VENDOR", "ACTIVE", null, null, null, "Lee Films",
                Instant.parse("2026-12-01T10:00:00Z"));

        Me me = as(fresh, "VENDOR").getMe(Empty.getDefaultInstance());
        assertThat(me).isEqualTo(Me.newBuilder().setId(fresh.toString()).setRole(Role.VENDOR)
                .setVendorName("Kim Films").setEmail(email(fresh)).setMustAcceptContentRights(true).build());
        assertThat(me.hasUsername() || me.hasFirstName() || me.hasLastName()).isFalse();

        assertThat(as(accepted, "VENDOR").getMe(Empty.getDefaultInstance()).getMustAcceptContentRights()).isFalse();
    }

    @Test
    @ApiTest("AccountService/GetMe")
    @AccessTest(value = "Query.me", role = "SUPER_ADMIN")
    @AccessTest(value = "Query.myProfile", role = "SUPER_ADMIN")
    void theSuperAdminSeesOnlyTheEmail() {
        UUID admin = insert("SUPER_ADMIN", "ACTIVE", null, null, null, null, null);

        Me me = as(admin, "SUPER_ADMIN").getMe(Empty.getDefaultInstance());

        assertThat(me).isEqualTo(Me.newBuilder().setId(admin.toString()).setRole(Role.SUPER_ADMIN)
                .setEmail(email(admin)).build());
    }

    @Test
    void theRoleShownIsTheAccountsNotTheTokens() {
        UUID mia = insert("CUSTOMER", "ACTIVE", "mia_k", "Mia", "Kim", null, null);
        assertThat(as(mia, "VENDOR").getMe(Empty.getDefaultInstance()).getRole()).isEqualTo(Role.CUSTOMER);
    }

    // ── who is calling (D24 a) ──────────────────────────────────────────────────────────────────────

    @Test
    @ApiTest("AccountService/GetMe")
    @AccessTest(value = "Query.me", role = AccessTest.NO_TOKEN)
    @AccessTest(value = "Query.myProfile", role = AccessTest.NO_TOKEN)
    void withoutAUserIsUnauthenticated() {
        insert("CUSTOMER", "ACTIVE", "mia_k", "Mia", "Kim", null, null);

        assertUnauthenticated(AccountServiceGrpc.newBlockingStub(channel));
        Metadata roleOnly = new Metadata();
        roleOnly.put(CallerContext.USER_ROLE, "CUSTOMER");
        assertUnauthenticated(AccountServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(roleOnly)));
    }

    @Test
    void aRoleOfNoContractOrNoRoleIsUnauthenticated() {
        UUID mia = insert("CUSTOMER", "ACTIVE", "mia_k", "Mia", "Kim", null, null);

        assertUnauthenticated(as(mia, "KING"));
        Metadata userOnly = new Metadata();
        userOnly.put(CallerContext.USER_ID, mia.toString());
        assertUnauthenticated(AccountServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(userOnly)));
    }

    // ── a token that outlived its account (D27 a) ───────────────────────────────────────────────────

    @Test
    void aRemovedSuspendedOrMissingAccountIsUnauthenticated() {
        UUID removed = insert("CUSTOMER", "REMOVED", "gone_u", "Gone", "User", null, null);
        UUID suspended = insert("CUSTOMER", "SUSPENDED", "held_u", "Held", "User", null, null);

        assertUnauthenticated(as(removed, "CUSTOMER"));
        assertUnauthenticated(as(suspended, "CUSTOMER"));
        assertUnauthenticated(as(UUID.randomUUID(), "CUSTOMER"));
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    /** A stub whose calls carry the user and role, as GraphQL sends them. */
    private AccountServiceGrpc.AccountServiceBlockingStub as(UUID userId, String role) {
        Metadata headers = new Metadata();
        headers.put(CallerContext.USER_ID, userId.toString());
        headers.put(CallerContext.USER_ROLE, role);
        return AccountServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    private static void assertUnauthenticated(AccountServiceGrpc.AccountServiceBlockingStub stub) {
        StatusRuntimeException e = catchThrowableOfType(StatusRuntimeException.class,
                () -> stub.getMe(Empty.getDefaultInstance()));
        assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
        assertThat(GrpcErrorMapper.toException(e).code()).isEqualTo(ErrorCode.UNAUTHENTICATED);
    }

    private static String email(UUID id) {
        return id.toString().substring(24) + "@example.test";
    }

    private UUID insert(String role, String status, String username, String first, String last, String vendorName,
            Instant rightsAcceptedAt) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name, vendor_name, "
                + "rights_accepted_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", id, role, status, email(id), username,
                first, last, vendorName, rightsAcceptedAt == null ? null : Timestamp.from(rightsAcceptedAt));
        return id;
    }
}
