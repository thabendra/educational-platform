package com.sparta.account.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.function.Supplier;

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

import com.sparta.account.admin.AccountListQueries.CustomerRow;
import com.sparta.account.admin.AccountListQueries.Page;
import com.sparta.account.admin.AccountListQueries.VendorRow;
import com.sparta.account.jwt.TestKeys;
import com.sparta.account.signup.TestRedis;
import com.sparta.account.user.UserStatus;
import com.sparta.platform.core.id.Ids;

/**
 * The Customers and Vendors reads on PostgreSQL with the real migrations (ACC-13 AC-1, AC-2, AC-4, AC-6, AC-7): the
 * filters, the escaping, the order, the totals, the latest invite, and the time of a page among 10,000 customers.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
class AccountListQueriesTest {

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

    @Autowired
    AccountListQueries lists;

    @BeforeEach
    void empty() {
        sql.update("DELETE FROM vendor_invites");
        sql.update("DELETE FROM outbox");
        sql.update("DELETE FROM users");
    }

    // ── customers: order, paging, totals ────────────────────────────────────────────────────────────

    @Test
    void newestSignUpsFirst_thenIdDescending_inPagesWithTheWholeTotal() {
        UUID oldest = customer("ann_a", "Ann", "Able", "ACTIVE", 0);
        UUID sameTimeA = customer("ben_b", "Ben", "Baker", "ACTIVE", 1);
        UUID sameTimeB = customer("cat_c", "Cat", "Cole", "SUSPENDED", 1);
        UUID newest = customer("dan_d", "Dan", "Dale", "ACTIVE", 2);
        // PostgreSQL orders uuids by their bytes, as their text sorts (Java's UUID.compareTo is signed)
        UUID[] sameTime = sameTimeA.toString().compareTo(sameTimeB.toString()) > 0 ? new UUID[] {sameTimeA, sameTimeB}
                : new UUID[] {sameTimeB, sameTimeA};

        Page<CustomerRow> first = lists.customers(null, null, 1, 2);
        Page<CustomerRow> second = lists.customers(null, null, 2, 2);

        assertThat(first.items()).extracting(CustomerRow::id).containsExactly(newest, sameTime[0]);
        assertThat(second.items()).extracting(CustomerRow::id).containsExactly(sameTime[1], oldest);
        assertThat(first.totalItems()).isEqualTo(4);
        assertThat(second.totalItems()).isEqualTo(4);
    }

    @Test
    void aPagePastTheLastIsEmptyWithTheRightTotal() {
        customer("ann_a", "Ann", "Able", "ACTIVE", 0);

        Page<CustomerRow> page = lists.customers(null, null, 9, 20);

        assertThat(page.items()).isEmpty();
        assertThat(page.totalItems()).isEqualTo(1);
    }

    @Test
    void aCustomerRowHasTheProfileStatusAndDates_only() {
        UUID id = customer("ann_a", "Ann", "Able", "SUSPENDED", 0);
        Instant login = T.plus(Duration.ofDays(2));
        Instant suspended = T.plus(Duration.ofDays(3));
        sql.update("UPDATE users SET last_login_at = ?, suspension_reason = 'spam', suspended_at = ?, "
                + "password_hash = 'argon2-secret', version = version + 1 WHERE id = ?", Timestamp.from(login),
                Timestamp.from(suspended), id);

        CustomerRow row = lists.customers(null, null, 1, 20).items().getFirst();

        assertThat(row).isEqualTo(new CustomerRow(id, "Ann", "Able", "ann_a", email(id), UserStatus.SUSPENDED, T,
                login, "spam", suspended));
        assertThat(CustomerRow.class.getRecordComponents()).extracting(c -> c.getName())
                .noneMatch(name -> name.toLowerCase().contains("password"));
    }

    // ── customers: status ───────────────────────────────────────────────────────────────────────────

    @Test
    void ac2_noStatusIsEveryoneButRemoved_aStatusIsOnlyThatOne() {
        UUID active = customer("ann_a", "Ann", "Able", "ACTIVE", 0);
        UUID suspended = customer("ben_b", "Ben", "Baker", "SUSPENDED", 1);
        customer("gone_g", "Gone", "User", "REMOVED", 2);
        vendor("Kim Films", "ACTIVE", 3);

        assertThat(lists.customers(null, null, 1, 20).items()).extracting(CustomerRow::id)
                .containsExactly(suspended, active);
        assertThat(lists.customers(null, UserStatus.SUSPENDED, 1, 20).items()).extracting(CustomerRow::id)
                .containsExactly(suspended);
        assertThat(lists.customers(null, UserStatus.SUSPENDED, 1, 20).totalItems()).isEqualTo(1);
    }

    // ── customers: search ───────────────────────────────────────────────────────────────────────────

    @Test
    void ac2_partOfTheNameUsernameOrEmailIgnoringCapitalLetters() {
        UUID john = customer("jsmith", "John", "Smith", "ACTIVE", 0);
        UUID byUsername = customer("johnny_b", "Bob", "Brown", "ACTIVE", 1);
        UUID byEmail = customer("zed_z", "Zed", "Zane", "ACTIVE", 2);
        sql.update("UPDATE users SET email = 'joh.zed@example.test', version = version + 1 WHERE id = ?", byEmail);
        customer("ann_a", "Ann", "Able", "ACTIVE", 3);

        assertThat(lists.customers("joh", null, 1, 20).items()).extracting(CustomerRow::id)
                .containsExactly(byEmail, byUsername, john);
        assertThat(lists.customers("JOH", null, 1, 20).items()).extracting(CustomerRow::id)
                .containsExactly(byEmail, byUsername, john);
        assertThat(lists.customers("john smi", null, 1, 20).items()).as("first and last name together")
                .extracting(CustomerRow::id).containsExactly(john);
        assertThat(lists.customers("joh", null, 1, 20).totalItems()).isEqualTo(3);
    }

    @Test
    void ac2_searchAndStatusTogether() {
        customer("john_a", "John", "Able", "ACTIVE", 0);
        UUID suspended = customer("john_s", "John", "Stone", "SUSPENDED", 1);

        assertThat(lists.customers("JOH", UserStatus.SUSPENDED, 1, 20).items()).extracting(CustomerRow::id)
                .containsExactly(suspended);
    }

    @Test
    void ac6_percentUnderscoreAndBackslashMatchThemselves() {
        UUID percent = customer("ann_a", "100%", "Able", "ACTIVE", 0);
        UUID underscore = customer("b_b", "Ben", "Baker", "ACTIVE", 1);
        UUID backslash = customer("catc","Cat\\Dog", "Cole", "ACTIVE", 2);
        customer("danny", "Dan", "Dale", "ACTIVE", 3);
        sql.update("UPDATE users SET email = 'plain' || substr(id::text, 25) || '@example.test', "
                + "version = version + 1");

        assertThat(lists.customers("%", null, 1, 20).items()).extracting(CustomerRow::id).containsExactly(percent);
        assertThat(lists.customers("_", null, 1, 20).items()).extracting(CustomerRow::id)
                .containsExactlyInAnyOrder(percent, underscore);   // the usernames ann_a and b_b
        assertThat(lists.customers("\\", null, 1, 20).items()).extracting(CustomerRow::id).containsExactly(backslash);
        assertThat(lists.customers("a%e", null, 1, 20).items()).as("no wildcard in the middle").isEmpty();
    }

    // ── one customer ────────────────────────────────────────────────────────────────────────────────

    @Test
    void oneCustomer_neitherARemovedOneNorAVendor() {
        UUID ann = customer("ann_a", "Ann", "Able", "ACTIVE", 0);
        UUID gone = customer("gone_g", "Gone", "User", "REMOVED", 1);
        UUID vendor = vendor("Kim Films", "ACTIVE", 2);

        assertThat(lists.customer(ann)).get().extracting(CustomerRow::username).isEqualTo("ann_a");
        assertThat(lists.customer(gone)).isEmpty();
        assertThat(lists.customer(vendor)).isEmpty();
        assertThat(lists.customer(UUID.randomUUID())).isEmpty();
    }

    // ── vendors ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    void ac4_aRemovedVendorIsListedOnlyWhenAskedFor() {
        UUID active = vendor("Kim Films", "ACTIVE", 0);
        UUID removed = vendor("Gone Films", "REMOVED", 1);
        customer("ann_a", "Ann", "Able", "ACTIVE", 2);

        assertThat(lists.vendors(null, null, 1, 20).items()).extracting(VendorRow::id).containsExactly(active);
        assertThat(lists.vendors(null, UserStatus.REMOVED, 1, 20).items()).extracting(VendorRow::id)
                .containsExactly(removed);
    }

    @Test
    void ac7_aSuspendedVendorHasTheReasonAndTime_anInviteSent49HoursAgoIsExpired() {
        UUID suspended = vendor("Kim Films", "SUSPENDED", 0);
        Instant at = T.plus(Duration.ofDays(1));
        sql.update("UPDATE users SET suspension_reason = 'copyright', suspended_at = ?, version = version + 1 "
                + "WHERE id = ?", Timestamp.from(at), suspended);
        UUID invited = vendor("New Films", "INVITED", 1);
        Instant sent = Instant.now().minus(Duration.ofHours(49));
        invite(invited, "SENT", sent, sent.plus(Duration.ofHours(48)));

        var rows = lists.vendors(null, null, 1, 20).items();

        assertThat(rows).extracting(VendorRow::id).containsExactly(invited, suspended);
        assertThat(rows.get(0).inviteStatus()).isEqualTo("EXPIRED");
        assertThat(rows.get(0).suspensionReason()).isNull();
        assertThat(rows.get(1)).isEqualTo(new VendorRow(suspended, "Kim Films", email(suspended),
                UserStatus.SUSPENDED, T, null, "copyright", at));
    }

    @Test
    void theInviteStatusIsTheLatestLinksAndOnlyWhileInvited() {
        UUID fresh = vendor("Fresh Films", "INVITED", 0);
        Instant now = Instant.now();
        invite(fresh, "EXPIRED", now.minus(Duration.ofHours(60)), now.minus(Duration.ofHours(12)));
        invite(fresh, "SENT", now.minus(Duration.ofHours(1)), now.plus(Duration.ofHours(47)));
        UUID none = vendor("No Link Films", "INVITED", 1);
        UUID active = vendor("Done Films", "ACTIVE", 2);
        invite(active, "USED", now.minus(Duration.ofDays(5)), now.minus(Duration.ofDays(3)));

        var rows = lists.vendors(null, null, 1, 20).items();

        assertThat(rows).extracting(VendorRow::id).containsExactly(active, none, fresh);
        assertThat(rows).extracting(VendorRow::inviteStatus).containsExactly(null, null, "SENT");
    }

    @Test
    void vendorsAreSearchedByVendorNameOrEmail_ignoringCapitalLetters() {
        UUID kim = vendor("Kim Films", "ACTIVE", 0);
        UUID byEmail = vendor("Lee Pictures", "ACTIVE", 1);
        sql.update("UPDATE users SET email = 'kimberly@example.test', version = version + 1 WHERE id = ?", byEmail);
        vendor("Other Studio", "ACTIVE", 2);
        customer("kim_k", "Kim", "Kay", "ACTIVE", 3);

        Page<VendorRow> page = lists.vendors("KIM", null, 1, 20);

        assertThat(page.items()).extracting(VendorRow::id).containsExactly(byEmail, kim);
        assertThat(page.totalItems()).isEqualTo(2);
    }

    // ── AC-1: 10,000 customers ──────────────────────────────────────────────────────────────────────

    @Test
    void ac1_pageOneAndPage500Of10000Customers_20RowsNewestFirst_eachInUnderTwoSeconds() {
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name, created_at) "
                + "SELECT gen_random_uuid(), 'CUSTOMER', CASE WHEN n % 10 = 0 THEN 'SUSPENDED' ELSE 'ACTIVE' END, "
                + "'user' || n || '@example.test', 'user_' || n, 'First' || n, 'Last' || n, "
                + "now() - (n || ' minutes')::interval FROM generate_series(1, 10000) AS n");
        sql.execute("ANALYZE users");
        lists.customers(null, null, 1, 20);   // the first query of a connection also loads its plan cache

        Page<CustomerRow> first = timed(() -> lists.customers(null, null, 1, 20));
        Page<CustomerRow> last = timed(() -> lists.customers(null, null, 500, 20));
        Page<CustomerRow> search = timed(() -> lists.customers("user_99", null, 1, 20));   // NFR-PE-06: 1.5 s

        assertThat(first.items()).hasSize(20).extracting(CustomerRow::username).first().isEqualTo("user_1");
        assertThat(first.items()).extracting(CustomerRow::signedUpAt).isSortedAccordingTo((a, b) -> b.compareTo(a));
        assertThat(last.items()).hasSize(20).extracting(CustomerRow::username).last().isEqualTo("user_10000");
        assertThat(first.totalItems()).isEqualTo(10_000);
        assertThat(last.totalItems()).isEqualTo(10_000);
        assertThat(search.totalItems()).isEqualTo(111);   // user_99, user_990–999, user_9900–9999
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    /** Runs a read and checks it took less than the page target, 2 s (NFR-PE-08; the search's 1.5 s). */
    private static <T> T timed(Supplier<T> read) {
        long start = System.nanoTime();
        T result = read.get();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(1500));
        return result;
    }

    private static String email(UUID id) {
        return id.toString().substring(24) + "@example.test";
    }

    /** A customer who signed up {@code days} days after T. */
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

    private void invite(UUID userId, String status, Instant createdAt, Instant expiresAt) {
        sql.update("INSERT INTO vendor_invites (id, user_id, token_hash, status, expires_at, created_at) "
                + "VALUES (?, ?, ?, ?, ?, ?)", Ids.newId(), userId,
                (UUID.randomUUID() + "" + UUID.randomUUID()).replace("-", ""), status, Timestamp.from(expiresAt), Timestamp.from(createdAt));
    }
}
