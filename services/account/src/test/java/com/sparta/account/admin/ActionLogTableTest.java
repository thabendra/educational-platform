package com.sparta.account.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.account.admin.ActionLog.Action;
import com.sparta.account.jwt.Role;
import com.sparta.account.jwt.TestKeys;
import com.sparta.platform.core.id.Ids;

/** ACC-14's action_log (V9) on a real PostgreSQL: its rows, checks, keys and indexes, and the append-only right. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
class ActionLogTableTest {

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
    ActionLog log;

    @Autowired
    PlatformTransactionManager transactions;

    UUID admin;
    UUID customer;

    @BeforeEach
    void accounts() {
        sql.update("DELETE FROM action_log");
        sql.update("DELETE FROM users");
        admin = Ids.newId();
        customer = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email) VALUES (?, 'SUPER_ADMIN', 'ACTIVE', ?)", admin,
                "admin@example.test");
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name) "
                + "VALUES (?, 'CUSTOMER', 'ACTIVE', ?, 'mia_k', 'Mia', 'Kim')", customer, "mia@example.test");
    }

    @Test
    void aRowKeepsWhoDidWhatToWhomWhyAndWhen() {
        UUID id = inTransaction(() -> log.add(admin, customer, Role.CUSTOMER, Action.SUSPEND, "spam"));

        Map<String, Object> row = sql.queryForMap("SELECT * FROM action_log WHERE id = ?", id);
        assertThat(row).containsEntry("actor_id", admin).containsEntry("target_id", customer)
                .containsEntry("target_role", "CUSTOMER").containsEntry("action", "SUSPEND")
                .containsEntry("reason", "spam").containsEntry("details", null);
        assertThat(row.get("created_at")).isNotNull();
    }

    @Test
    void aRenamesRowKeepsTheOldAndTheNewNameAsDetails() throws Exception {   // ACC-16 AC-1, shown by ACC-18
        UUID vendor = Ids.newId();
        sql.update("INSERT INTO users (id, role, status, email, vendor_name) VALUES (?, 'VENDOR', 'ACTIVE', ?, ?)",
                vendor, "club@example.test", "New \"Club\"");

        UUID id = inTransaction(() -> log.add(admin, vendor, Role.VENDOR, Action.RENAME_VENDOR, null,
                Map.of("oldName", "Old Club", "newName", "New \"Club\"")));

        assertThat(sql.queryForObject("SELECT details ->> 'oldName' FROM action_log WHERE id = ?", String.class, id))
                .isEqualTo("Old Club");
        assertThat(sql.queryForObject("SELECT details ->> 'newName' FROM action_log WHERE id = ?", String.class, id))
                .isEqualTo("New \"Club\"");   // JSON, so quotes in a name are kept
        UUID plain = inTransaction(() -> log.add(admin, customer, Role.CUSTOMER, Action.SUSPEND, "spam"));
        assertThat(sql.queryForObject("SELECT details IS NULL FROM action_log WHERE id = ?", Boolean.class, plain))
                .isTrue();
    }

    @Test
    void aRowIsWrittenOnlyInTheChangesTransaction() {
        assertThatThrownBy(() -> log.add(admin, customer, Role.CUSTOMER, Action.REACTIVATE, null))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThat(sql.queryForObject("SELECT count(*) FROM action_log", Long.class)).isZero();
    }

    @Test
    void theChecksRefuseAnUnknownActionOrARoleThatIsNoTarget() {
        assertThatThrownBy(() -> insert("DELETE_CUSTOMER", "CUSTOMER")).isInstanceOf(
                DataIntegrityViolationException.class).hasMessageContaining("action_log_action_ck");
        assertThatThrownBy(() -> insert("SUSPEND", "SUPER_ADMIN")).isInstanceOf(
                DataIntegrityViolationException.class).hasMessageContaining("action_log_target_role_ck");
    }

    @Test
    void theActorAndTheTargetMustBeAccounts() {
        assertThatThrownBy(() -> sql.update("INSERT INTO action_log (id, actor_id, target_id, target_role, action) "
                + "VALUES (?, ?, ?, 'CUSTOMER', 'SUSPEND')", Ids.newId(), admin, Ids.newId()))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("action_log_target_id_fk");
        assertThatThrownBy(() -> sql.update("INSERT INTO action_log (id, actor_id, target_id, target_role, action) "
                + "VALUES (?, ?, ?, 'CUSTOMER', 'SUSPEND')", Ids.newId(), Ids.newId(), customer))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("action_log_actor_id_fk");
    }

    @Test
    void theIndexesAreTheSpecs() {
        List<String> indexes = sql.queryForList("SELECT indexdef FROM pg_indexes WHERE tablename = 'action_log' "
                + "ORDER BY indexname", String.class);
        assertThat(indexes).anyMatch(i -> i.contains("action_log_created_idx") && i.contains("(created_at)"))
                .anyMatch(i -> i.contains("action_log_target_created_idx") && i.contains("(target_id, created_at)"));
    }

    @Test
    void theAppsRoleMayAddReadAndDeleteButNeverChangeARow() throws IOException {   // the migration's DO block
        String role = sql.queryForObject("SELECT current_database() || '_app'", String.class);
        sql.execute("DO $$ BEGIN CREATE ROLE \"" + role + "\"; EXCEPTION WHEN duplicate_object THEN NULL; END $$");
        sql.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON action_log TO \"" + role + "\"");   // as on kind

        sql.execute(revokeBlock());

        assertThat(sql.queryForList("SELECT privilege_type FROM information_schema.role_table_grants "
                + "WHERE table_name = 'action_log' AND grantee = ?", String.class, role))
                .containsExactlyInAnyOrder("SELECT", "INSERT", "DELETE");
    }

    /** The DO block of V9, as Flyway ran it: it revokes only where the role exists. */
    private static String revokeBlock() throws IOException {
        String migration = new ClassPathResource("db/migration/V9__create_action_log.sql")
                .getContentAsString(StandardCharsets.UTF_8);
        return migration.substring(migration.indexOf("DO $$"), migration.lastIndexOf("$$") + 2);
    }

    private void insert(String action, String targetRole) {
        sql.update("INSERT INTO action_log (id, actor_id, target_id, target_role, action) VALUES (?, ?, ?, ?, ?)",
                Ids.newId(), admin, customer, targetRole, action);
    }

    private <T> T inTransaction(java.util.function.Supplier<T> work) {   // as the change's transaction does it
        return new TransactionTemplate(transactions).execute(tx -> work.get());
    }
}
