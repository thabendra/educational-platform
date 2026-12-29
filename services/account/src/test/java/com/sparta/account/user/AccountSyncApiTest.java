package com.sparta.account.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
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
import com.sparta.contracts.account.v1.AccountStatus;
import com.sparta.contracts.account.v1.AccountSyncItem;
import com.sparta.contracts.account.v1.AccountSyncPage;
import com.sparta.contracts.account.v1.AccountSyncServiceGrpc;
import com.sparta.contracts.common.v1.Role;
import com.sparta.contracts.common.v1.SyncPageRequest;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.GrpcErrorMapper;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.testing.ApiTest;

import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;

/**
 * AccountSyncService/ListAccountsForSync on a whole Account with PostgreSQL (ACC-04 AC-7, the contract test): the
 * real gRPC server with the platform's interceptors and error handler, reached in memory. The rows are inserted
 * directly, with UUIDv7 ids as Account makes them.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + AccountSyncApiTest.SERVER,
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
class AccountSyncApiTest {

    static final String SERVER = "account-sync-test";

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
    AccountSyncServiceGrpc.AccountSyncServiceBlockingStub sync;

    @BeforeEach
    void connect() {
        sql.update("DELETE FROM outbox");
        sql.update("DELETE FROM users");
        channel = InProcessChannelBuilder.forName(SERVER).build();
        sync = AccountSyncServiceGrpc.newBlockingStub(channel);
    }

    @AfterEach
    void disconnect() {
        channel.shutdownNow();
    }

    // ── AC-7: 1,234 users, pages of 500 → 3 pages, ids ascending, no email ─────────────────────────────

    @Test
    @ApiTest("AccountSyncService/ListAccountsForSync")
    void ac7_1234UsersInPagesOf500AreThreePagesInIdOrderWithoutAnEmail() {
        List<UUID> ids = customers(1234);

        List<AccountSyncPage> pages = new ArrayList<>();
        String after = "";
        do {
            AccountSyncPage page = sync.listAccountsForSync(request(after, 500));
            pages.add(page);
            after = page.getNextAfterId();
        } while (!after.isEmpty());

        assertThat(pages).extracting(AccountSyncPage::getItemsCount).containsExactly(500, 500, 234);
        List<UUID> got = pages.stream().flatMap(p -> p.getItemsList().stream())
                .map(item -> UUID.fromString(item.getUserId())).toList();
        assertThat(got).isEqualTo(ids).isSorted();
        assertThat(pages.get(0).getNextAfterId()).isEqualTo(got.get(499).toString());
        assertThat(AccountSyncItem.getDescriptor().getFields())
                .noneMatch(field -> field.getName().contains("email") || field.getName().contains("password"));
        for (AccountSyncPage page : pages) {
            assertThat(page.toByteString().toStringUtf8()).doesNotContain("@example.test").doesNotContain("argon2");
        }
    }

    @Test
    @ApiTest("AccountSyncService/ListAccountsForSync")
    void everyRoleAndStatusIsListedWithItsFields_removedOnesToo() {
        UUID customer = insert("CUSTOMER", "ACTIVE", "mia_k", "Mia", "Kim", null, null);
        UUID vendor = insert("VENDOR", "ACTIVE", null, null, null, "Kim Films", Instant.parse("2026-12-01T10:00:00Z"));
        UUID invited = insert("VENDOR", "INVITED", null, null, null, "New Films", null);
        UUID admin = insert("SUPER_ADMIN", "SUSPENDED", null, null, null, null, null);
        UUID removed = insert("CUSTOMER", "REMOVED", "gone_user", "Gone", "User", null, null);
        sql.update("UPDATE users SET first_name = 'Mia-Rose', version = version + 1 WHERE id = ?", customer);

        List<AccountSyncItem> items = sync.listAccountsForSync(request("", 0)).getItemsList();

        assertThat(items).extracting(AccountSyncItem::getUserId)
                .containsExactly(customer.toString(), vendor.toString(), invited.toString(), admin.toString(),
                        removed.toString());
        assertThat(items.get(0)).isEqualTo(AccountSyncItem.newBuilder().setUserId(customer.toString())
                .setRole(Role.CUSTOMER).setStatus(AccountStatus.ACTIVE).setUsername("mia_k")
                .setFirstName("Mia-Rose").setLastName("Kim").setVersion(1).build());
        assertThat(items.get(1)).isEqualTo(AccountSyncItem.newBuilder().setUserId(vendor.toString())
                .setRole(Role.VENDOR).setStatus(AccountStatus.ACTIVE).setVendorName("Kim Films")
                .setContentRightsAccepted(true).build());
        assertThat(items.get(1).hasUsername()).as("no username for a vendor").isFalse();
        assertThat(items.get(2).getStatus()).isEqualTo(AccountStatus.INVITED);
        assertThat(items.get(2).getContentRightsAccepted()).isFalse();
        assertThat(items.get(3).getRole()).isEqualTo(Role.SUPER_ADMIN);
        assertThat(items.get(3).getStatus()).isEqualTo(AccountStatus.SUSPENDED);
        assertThat(items.get(4).getStatus()).isEqualTo(AccountStatus.REMOVED);
    }

    // ── page sizes (decision D15 a) and the cursor ───────────────────────────────────────────────

    @Test
    @ApiTest("AccountSyncService/ListAccountsForSync")
    void anUnsetPageSizeIs500AndOneAbove1000Is1000() {
        customers(1001);

        assertThat(sync.listAccountsForSync(request("", 0)).getItemsCount()).isEqualTo(500);
        assertThat(sync.listAccountsForSync(request("", -3)).getItemsCount()).isEqualTo(500);
        assertThat(sync.listAccountsForSync(request("", 5000)).getItemsCount()).isEqualTo(1000);
        assertThat(sync.listAccountsForSync(request("", 1001)).getItemsCount()).isEqualTo(1000);
    }

    @Test
    @ApiTest("AccountSyncService/ListAccountsForSync")
    void aPageThatIsNotFullIsTheLast_evenWhenItEndsExactlyAtTheLastAccount() {
        List<UUID> ids = customers(4);

        AccountSyncPage notFull = sync.listAccountsForSync(request("", 5));
        assertThat(notFull.getItemsCount()).isEqualTo(4);
        assertThat(notFull.getNextAfterId()).isEmpty();

        AccountSyncPage full = sync.listAccountsForSync(request("", 4));
        assertThat(full.getNextAfterId()).isEqualTo(ids.get(3).toString());
        AccountSyncPage after = sync.listAccountsForSync(request(full.getNextAfterId(), 4));
        assertThat(after.getItemsCount()).isZero();
        assertThat(after.getNextAfterId()).isEmpty();
    }

    @Test
    @ApiTest("AccountSyncService/ListAccountsForSync")
    void anAccountCreatedDuringTheResyncComesInALaterPage() {
        customers(3);
        AccountSyncPage first = sync.listAccountsForSync(request("", 3));
        UUID late = customers(1).get(0);

        AccountSyncPage next = sync.listAccountsForSync(request(first.getNextAfterId(), 3));
        assertThat(next.getItemsList()).extracting(AccountSyncItem::getUserId).containsExactly(late.toString());
    }

    @Test
    @ApiTest("AccountSyncService/ListAccountsForSync")
    void anEmptyTableIsOneEmptyLastPage() {
        AccountSyncPage page = sync.listAccountsForSync(request("", 500));
        assertThat(page.getItemsCount()).isZero();
        assertThat(page.getNextAfterId()).isEmpty();
    }

    @Test
    @ApiTest("AccountSyncService/ListAccountsForSync")
    void anAfterIdThatIsNotAUuidIsInvalidArgumentFieldInvalid() {
        StatusRuntimeException e = catchThrowableOfType(StatusRuntimeException.class,
                () -> sync.listAccountsForSync(request("not-a-uuid", 10)));

        assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
        SpartaException back = GrpcErrorMapper.toException(e);
        assertThat(back.code()).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(back.field()).isEqualTo("after_id");
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────

    private static SyncPageRequest request(String afterId, int pageSize) {
        return SyncPageRequest.newBuilder().setAfterId(afterId).setPageSize(pageSize).build();
    }

    /** That many customers, in the order Account would make them (UUIDv7 ids rise). */
    private List<UUID> customers(int count) {
        List<Object[]> rows = new ArrayList<>();
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            UUID id = Ids.newId();
            ids.add(id);
            String n = id.toString().substring(24);
            rows.add(new Object[] {id, "u" + n + "@example.test", "u_" + n, "$argon2id$fake"});
        }
        sql.batchUpdate("INSERT INTO users (id, role, status, email, username, first_name, last_name, password_hash) "
                + "VALUES (?, 'CUSTOMER', 'ACTIVE', ?, ?, 'Ann', 'Lee', ?)", rows);
        return ids.stream().sorted().toList();
    }

    private UUID insert(String role, String status, String username, String first, String last, String vendorName,
            Instant rightsAcceptedAt) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name, vendor_name, "
                + "rights_accepted_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", id, role, status,
                id.toString().substring(24) + "@example.test", username, first, last, vendorName,
                rightsAcceptedAt == null ? null : Timestamp.from(rightsAcceptedAt));
        return id;
    }
}
