package com.sparta.account.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.account.jwt.Role;
import com.sparta.account.jwt.TestKeys;
import com.sparta.platform.core.id.Ids;

/** ACC-03's users table (V1, V2) on a real PostgreSQL, and the lookups sign-up makes. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
class UsersTableTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @DynamicPropertySource
    static void signingKeys(DynamicPropertyRegistry registry) {
        registry.add("sparta.account.jwt.key-set-file", TestKeys::keySetFile);
    }

    @Autowired
    JdbcTemplate sql;

    @Autowired
    UserRepository users;

    @BeforeEach
    void empty() {
        sql.update("DELETE FROM users");
    }

    // ── the lookups of sign-up ────────────────────────────────────────────────

    @Test
    void anEmailIsTakenIgnoringCapitalLetters() {
        customer("John.Smith@Example.test", "john_1");

        assertThat(users.emailTaken("john.smith@example.test")).isTrue();
        assertThat(users.emailTaken("JOHN.SMITH@EXAMPLE.TEST")).isTrue();
        assertThat(users.emailTaken("other@example.test")).isFalse();
    }

    @Test
    void aUsernameIsTakenIgnoringCapitalLetters() {   // AC-2's lookup: "john_1" exists, "John_1" is taken
        customer("a@example.test", "john_1");

        assertThat(users.usernameTaken("John_1")).isTrue();
        assertThat(users.usernameTaken("JOHN_1")).isTrue();
        assertThat(users.usernameTaken("john_2")).isFalse();
    }

    @Test
    void aRemovedAccountsEmailStaysTaken() {   // CR-10: a removed vendor's email is still reserved
        insert(Ids.newId(), "VENDOR", "REMOVED", "gone@example.test", null, null, null, "Gone Films");

        assertThat(users.emailTaken("Gone@Example.test")).isTrue();
    }

    @Test
    void theLookupsUseTheUniqueIndexes() {   // not a scan of every account
        for (int i = 0; i < 50; i++) {
            customer("user" + i + "@example.test", "user_" + i);
        }
        sql.execute("ANALYZE users");
        sql.execute("SET enable_seqscan = off");
        try {
            assertThat(plan("SELECT 1 FROM users WHERE lower(email) = lower('USER7@example.test')"))
                    .contains("users_email_uk");
            assertThat(plan("SELECT 1 FROM users WHERE lower(username) = lower('User_7')"))
                    .contains("users_username_uk");
        } finally {
            sql.execute("RESET enable_seqscan");
        }
    }

    @Test
    void aRowLoadsWithItsRoleStatusAndFields() {
        UUID id = customer("Mia@Example.test", "Mia_K");

        User user = users.findById(id).orElseThrow();

        assertThat(user.getRole()).isEqualTo(Role.CUSTOMER);
        assertThat(user.getStatus()).isEqualTo(UserStatus.ACTIVE);
        assertThat(user.getEmail()).isEqualTo("Mia@Example.test");   // kept as typed
        assertThat(user.getUsername()).isEqualTo("Mia_K");
        assertThat(user.getFirstName()).isEqualTo("Mia");
        assertThat(user.getCreatedAt()).isNotNull();
        assertThat(user.getVersion()).isZero();
        assertThat(user.toString()).doesNotContain("Mia@Example.test").doesNotContain("argon2");
    }

    // ── what the table refuses ────────────────────────────────────────────────

    @Test
    void twoAccountsCantShareAnEmailEvenInOtherCapitals() {   // NFR-DI-01
        customer("same@example.test", "first_one");

        assertThatThrownBy(() -> customer("SAME@example.test", "second_one"))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("users_email_uk");
    }

    @Test
    void twoAccountsCantShareAUsernameEvenInOtherCapitals() {
        customer("a@example.test", "john_1");

        assertThatThrownBy(() -> customer("b@example.test", "John_1"))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("users_username_uk");
    }

    @Test
    void twoVendorsCantShareAVendorNameButManyAccountsHaveNoUsername() {
        insert(Ids.newId(), "VENDOR", "ACTIVE", "v1@example.test", null, null, null, "Blue Films");
        insert(Ids.newId(), "SUPER_ADMIN", "ACTIVE", "admin@example.test", null, null, null, null);

        assertThatThrownBy(() -> insert(Ids.newId(), "VENDOR", "ACTIVE", "v2@example.test", null, null, null,
                "BLUE films")).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("users_vendor_name_uk");
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
            "ADMIN,       ACTIVE,  u1, Ann, Lee, -,     users_role_ck",
            "CUSTOMER,    DELETED, u1, Ann, Lee, -,     users_status_ck",
            "CUSTOMER,    ACTIVE,  -,  Ann, Lee, -,     users_customer_fields_ck",
            "CUSTOMER,    ACTIVE,  u1, -,   Lee, -,     users_customer_fields_ck",
            "CUSTOMER,    ACTIVE,  u1, Ann, -,   -,     users_customer_fields_ck",
            "VENDOR,      ACTIVE,  -,  -,   -,   -,     users_vendor_fields_ck",
    })
    void theChecksRefuseABadRow(String role, String status, String username, String first, String last, String vendor,
            String check) {
        assertThatThrownBy(() -> insert(Ids.newId(), role, status, "x@example.test", username, first, last, vendor))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining(check);
    }

    @Test
    void aNegativeVersionIsRefused() {
        assertThatThrownBy(() -> sql.update("INSERT INTO users (id, role, status, email, vendor_name, version) "
                + "VALUES (?, 'VENDOR', 'ACTIVE', 'v@example.test', 'V', -1)", Ids.newId()))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("users_version_ck");
    }

    @Test
    void theColumnLengthsAreTheSpecs() {
        assertThat(sql.queryForList("SELECT column_name || ':' || coalesce(character_maximum_length, 0) "
                + "FROM information_schema.columns WHERE table_name = 'users' AND data_type = 'character varying' "
                + "ORDER BY column_name", String.class)).containsExactly("email:254", "first_name:50", "last_name:50",
                "password_hash:255", "role:16", "status:16", "status_before_suspension:16", "suspension_reason:500",
                "username:30", "vendor_name:50");
    }

    // ── the trigger (V2) ──────────────────────────────────────────────────────

    @Test
    void anUpdateMustRaiseTheVersionAndSetsUpdatedAt() {
        UUID id = customer("t@example.test", "trigger_1");
        Timestamp before = sql.queryForObject("SELECT updated_at FROM users WHERE id = ?", Timestamp.class, id);

        assertThatThrownBy(() -> sql.update("UPDATE users SET last_login_at = now() WHERE id = ?", id))
                .hasMessageContaining("version not raised on users");

        sql.update("UPDATE users SET last_login_at = now(), version = version + 1 WHERE id = ?", id);
        Timestamp after = sql.queryForObject("SELECT updated_at FROM users WHERE id = ?", Timestamp.class, id);
        assertThat(after).isAfter(before);
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private UUID customer(String email, String username) {
        UUID id = Ids.newId();
        insert(id, "CUSTOMER", "ACTIVE", email, username, "Mia", "Kim", null);
        return id;
    }

    // ── a new password (ACC-10, ACC-12) ───────────────────────────────────────

    @Test
    void aNewPasswordSetsTheHashTheTimeAndTheNextVersionOfAnActiveAccount() {
        UUID id = customer("newpass@example.test", "newpass");
        java.time.Instant changed = java.time.Instant.parse("2026-12-29T10:00:00.123Z");

        assertThat(inTransaction(() -> users.changePassword(id, "$argon2id$new", changed))).contains(1L);

        assertThat(sql.queryForMap("SELECT password_hash, password_changed_at, version FROM users WHERE id = ?", id))
                .containsEntry("password_hash", "$argon2id$new")
                .containsEntry("password_changed_at", Timestamp.from(changed)).containsEntry("version", 1L);
    }

    @Test
    void aNewPasswordLeavesASuspendedOrMissingAccountAlone() {
        UUID id = Ids.newId();
        insert(id, "CUSTOMER", "SUSPENDED", "held@example.test", "held", "Mia", "Kim", null);

        assertThat(inTransaction(() -> users.changePassword(id, "$argon2id$new", java.time.Instant.now()))).isEmpty();
        assertThat(inTransaction(() -> users.changePassword(Ids.newId(), "$argon2id$new", java.time.Instant.now())))
                .isEmpty();
        assertThat(sql.queryForObject("SELECT password_changed_at FROM users WHERE id = ?", Timestamp.class, id))
                .isNull();
    }

    // ── suspend and reactivate (ACC-14) ─────────────────────────────────────────

    @Test
    void aSuspendSetsTheReasonAndTheTimeOfAnActiveAccountOfTheExpectedRole() {
        UUID id = customer("held@example.test", "held");

        assertThat(inTransaction(() -> users.suspend(id, "CUSTOMER", "spam"))).contains(1L);

        assertThat(sql.queryForMap("SELECT status, suspension_reason, suspended_at IS NOT NULL AS since, version "
                + "FROM users WHERE id = ?", id)).containsEntry("status", "SUSPENDED")
                .containsEntry("suspension_reason", "spam").containsEntry("since", true).containsEntry("version", 1L);
    }

    @Test
    void aSuspendChangesNothingForAnotherRoleASuspendedAccountOrNoAccount() {   // FR-CM-09, AC-4
        UUID id = customer("held@example.test", "held");

        assertThat(inTransaction(() -> users.suspend(id, "VENDOR", "spam"))).isEmpty();
        assertThat(inTransaction(() -> users.suspend(id, "CUSTOMER", "spam"))).contains(1L);
        assertThat(inTransaction(() -> users.suspend(id, "CUSTOMER", "again"))).isEmpty();
        assertThat(inTransaction(() -> users.suspend(Ids.newId(), "CUSTOMER", "spam"))).isEmpty();
        assertThat(sql.queryForObject("SELECT suspension_reason FROM users WHERE id = ?", String.class, id))
                .isEqualTo("spam");
    }

    @Test
    void aReactivateClearsTheReasonAndTheTimeOfASuspendedAccountOnly() {   // FR-CM-05
        UUID id = customer("back@example.test", "back");
        assertThat(inTransaction(() -> users.reactivate(id, "CUSTOMER"))).isEmpty();   // ACTIVE: nothing to do
        inTransaction(() -> users.suspend(id, "CUSTOMER", "spam"));

        assertThat(inTransaction(() -> users.reactivate(id, "VENDOR"))).isEmpty();
        assertThat(inTransaction(() -> users.reactivate(id, "CUSTOMER"))).contains(2L);

        assertThat(sql.queryForMap("SELECT status, suspension_reason, suspended_at FROM users WHERE id = ?", id))
                .containsEntry("status", "ACTIVE").containsEntry("suspension_reason", null)
                .containsEntry("suspended_at", null);
        assertThat(inTransaction(() -> users.reactivate(id, "CUSTOMER"))).isEmpty();
    }

    // ── vendors: the status before the suspension, and rename (ACC-16) ──────────

    @Test
    void anInvitedVendorSuspendedIsInvitedAgainAfterReactivate() {   // AC-4, FR-VM-06
        UUID id = vendor("Invited Club", "INVITED");

        assertThat(inTransaction(() -> users.suspend(id, "VENDOR", "spam"))).contains(1L);
        assertThat(sql.queryForMap("SELECT status, status_before_suspension FROM users WHERE id = ?", id))
                .containsEntry("status", "SUSPENDED").containsEntry("status_before_suspension", "INVITED");
        assertThat(inTransaction(() -> users.reactivate(id, "VENDOR"))).contains(2L);

        assertThat(sql.queryForMap("SELECT status, status_before_suspension, suspension_reason FROM users "
                + "WHERE id = ?", id)).containsEntry("status", "INVITED").containsEntry("status_before_suspension", null)
                .containsEntry("suspension_reason", null);
    }

    @Test
    void anActiveAccountComesBackActiveAndOneSuspendedBeforeTheColumnToo() {   // D64 a
        UUID vendor = vendor("Active Club", "ACTIVE");
        UUID mia = customer("mia.back@example.test", "mia_back");
        inTransaction(() -> users.suspend(vendor, "VENDOR", "spam"));
        inTransaction(() -> users.suspend(mia, "CUSTOMER", "spam"));
        assertThat(sql.queryForObject("SELECT status_before_suspension FROM users WHERE id = ?", String.class, mia))
                .isEqualTo("ACTIVE");
        sql.update("UPDATE users SET status_before_suspension = NULL, version = version + 1 WHERE id = ?", mia);

        inTransaction(() -> users.reactivate(vendor, "VENDOR"));
        inTransaction(() -> users.reactivate(mia, "CUSTOMER"));

        assertThat(sql.queryForList("SELECT status FROM users WHERE id IN (?, ?)", String.class, vendor, mia))
                .containsOnly("ACTIVE");
    }

    @Test
    void theStatusBeforeASuspensionIsActiveOrInvitedOnly() {
        UUID id = vendor("Check Club", "ACTIVE");

        assertThatThrownBy(() -> sql.update("UPDATE users SET status_before_suspension = 'REMOVED', "
                + "version = version + 1 WHERE id = ?", id)).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("users_status_before_suspension_ck");
    }

    @Test
    void aRenameChangesAVendorsNameAndVersionOnly() {   // AC-1
        UUID id = vendor("Old Club", "ACTIVE");

        assertThat(inTransaction(() -> users.renameVendor(id, "New Club"))).contains(1L);

        assertThat(sql.queryForMap("SELECT vendor_name, status FROM users WHERE id = ?", id))
                .containsEntry("vendor_name", "New Club").containsEntry("status", "ACTIVE");
        assertThat(inTransaction(() -> users.renameVendor(id, "new club"))).contains(2L);   // its own name, new case
    }

    @Test
    void aRenameIsOnlyForAVendorThatIsNotRemovedAndNeverToATakenName() {   // AC-2, CR-12
        UUID removed = vendor("Gone Club", "REMOVED");
        UUID mia = customer("mia.rename@example.test", "mia_rename");
        UUID id = vendor("Free Club", "SUSPENDED");

        assertThat(inTransaction(() -> users.renameVendor(removed, "Back Club"))).isEmpty();
        assertThat(inTransaction(() -> users.renameVendor(mia, "Mia Club"))).isEmpty();
        assertThat(inTransaction(() -> users.renameVendor(Ids.newId(), "Ghost Club"))).isEmpty();
        assertThatThrownBy(() -> inTransaction(() -> users.renameVendor(id, "GONE CLUB")))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("users_vendor_name_uk");
        assertThat(inTransaction(() -> users.renameVendor(id, "Still Club"))).contains(1L);   // suspended: allowed
    }

    private UUID vendor(String name, String status) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, vendor_name) VALUES (?, 'VENDOR', ?, ?, ?)", id,
                status, name.toLowerCase().replace(' ', '.') + "@example.test", name);
        return id;
    }

    @Autowired
    org.springframework.transaction.PlatformTransactionManager transactions;

    private <T> T inTransaction(java.util.function.Supplier<T> work) {   // as the caller's transaction does it
        return new org.springframework.transaction.support.TransactionTemplate(transactions)
                .execute(tx -> work.get());
    }

    private void insert(UUID id, String role, String status, String email, String username, String first,
            String last, String vendor) {
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name, vendor_name, "
                + "password_hash) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", id, role, status, email, username, first, last,
                vendor, "$argon2id$v=19$m=19456,t=2,p=1$c2FsdA$aGFzaA");   // a made-up hash: only its form matters
    }

    private String plan(String query) {
        List<String> lines = sql.queryForList("EXPLAIN " + query, String.class);
        return String.join("\n", lines);
    }
}
