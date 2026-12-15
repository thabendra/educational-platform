package com.sparta.platform.core.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.platform.core.data.OptimisticUpdate;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.id.Ids;

/**
 * db/common/V0_1 on a real PostgreSQL, applied by Flyway in the order a service uses:
 * classpath:db/common, then classpath:db/migration (here the test-only table "example").
 */
@Testcontainers
class SetUpdatedAtTriggerTest {

    private static final String APP_USER = "example_app";
    private static final String APP_PASSWORD = "test-only-password";

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("example").withUsername("example_migrator").withPassword("test-only-password");

    @BeforeAll
    static void migrate() throws SQLException {
        var result = Flyway.configure()
                .dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
                .locations("classpath:db/common", "classpath:db/migration")
                .load()
                .migrate();
        assertThat(result.migrations).extracting(m -> m.version).containsExactly("0.1", "1", "2", "3");

        // A row-only user, like <svc>_app in deploy/sql/bootstrap-databases.sql.
        try (Connection c = owner(); Statement s = c.createStatement()) {
            s.execute("CREATE ROLE " + APP_USER + " LOGIN PASSWORD '" + APP_PASSWORD + "'");
            s.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON example TO " + APP_USER);
        }
    }

    @Test
    void anUpdateThatRaisesVersionSetsUpdatedAt() throws Exception {
        UUID id = insert("first");
        Row before = read(id);
        assertThat(before.version).isZero();
        assertThat(before.updatedAt).isEqualTo(before.createdAt);

        Thread.sleep(5);
        int changed = update(owner(), "UPDATE example SET name = 'second', version = version + 1 WHERE id = ?", id);

        Row after = read(id);
        assertThat(changed).isEqualTo(1);
        assertThat(after.name).isEqualTo("second");
        assertThat(after.version).isEqualTo(1);
        assertThat(after.updatedAt).isAfter(after.createdAt);
        assertThat(after.createdAt).isEqualTo(before.createdAt);
    }

    @Test
    void anUpdateThatDoesNotRaiseVersionIsRefusedAndChangesNothing() throws Exception {      // AC-13
        UUID id = insert("kept");
        Row before = read(id);

        assertThatThrownBy(() -> update(owner(), "UPDATE example SET name = 'lost' WHERE id = ?", id))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("version not raised on example")
                .satisfies(e -> assertThat(((SQLException) e).getSQLState()).isEqualTo("P0001"));

        assertThat(read(id)).isEqualTo(before);
    }

    @Test
    void lowerOrEqualVersionIsRefusedToo() throws Exception {
        UUID id = insert("kept");
        update(owner(), "UPDATE example SET name = 'v1', version = version + 1 WHERE id = ?", id);

        assertThatThrownBy(() -> update(owner(), "UPDATE example SET name = 'back', version = 0 WHERE id = ?", id))
                .hasMessageContaining("version not raised");
        assertThat(read(id).name).isEqualTo("v1");
    }

    @Test
    void theApplicationTimeIsIgnoredOnlyTheDatabaseSetsUpdatedAt() throws Exception {      // A-29
        UUID id = insert("t");
        update(owner(), "UPDATE example SET version = version + 1, updated_at = '2000-01-01Z' WHERE id = ?", id);

        assertThat(read(id).updatedAt.toInstant()).isAfter(java.time.Instant.parse("2020-01-01T00:00:00Z"));
    }

    @Test
    void theRowOnlyAppUserPassesTheTrigger() throws Exception {
        UUID id = insert("app");
        try (Connection app = DriverManager.getConnection(DB.getJdbcUrl(), APP_USER, APP_PASSWORD)) {
            int changed = update(app, "UPDATE example SET name = 'by app', version = version + 1 WHERE id = ?", id);
            assertThat(changed).isEqualTo(1);
        }
        assertThat(read(id).version).isEqualTo(1);
    }

    @Test
    void anUpdateMatchingNoRowDoesNotFire() throws Exception {
        int changed = update(owner(), "UPDATE example SET name = 'x' WHERE id = ?", Ids.newId());
        assertThat(changed).isZero();
    }

    @Test
    void aNativeUpdateWithAStaleVersionChangesNoRowAndRequireOneRowRefuses() throws Exception {   // AC-5
        UUID id = insert("v0");
        for (int i = 0; i < 4; i++) {
            update(owner(), "UPDATE example SET version = version + 1 WHERE id = ?", id);
        }
        assertThat(read(id).version).isEqualTo(4);

        int changed = update(owner(),
                "UPDATE example SET name = 'stale', version = version + 1 WHERE id = ? AND version = 3", id);

        assertThat(changed).isZero();
        assertThatThrownBy(() -> OptimisticUpdate.requireOneRow(changed))
                .isInstanceOfSatisfying(SpartaException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.EDIT_CONFLICT));
        assertThat(read(id).name).isEqualTo("v0");
        assertThat(read(id).version).isEqualTo(4);
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private record Row(String name, long version, Timestamp createdAt, Timestamp updatedAt) {
    }

    private static Connection owner() throws SQLException {
        return DriverManager.getConnection(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
    }

    private static UUID insert(String name) throws SQLException {
        UUID id = Ids.newId();
        try (Connection c = owner(); PreparedStatement p = c.prepareStatement("INSERT INTO example (id, name) VALUES (?, ?)")) {
            p.setObject(1, id);
            p.setString(2, name);
            p.executeUpdate();
        }
        return id;
    }

    private static int update(Connection c, String sql, UUID id) throws SQLException {
        try (c; PreparedStatement p = c.prepareStatement(sql)) {
            p.setObject(1, id);
            return p.executeUpdate();
        }
    }

    private static Row read(UUID id) throws SQLException {
        try (Connection c = owner();
             PreparedStatement p = c.prepareStatement(
                     "SELECT name, version, created_at, updated_at FROM example WHERE id = ?")) {
            p.setObject(1, id);
            try (ResultSet r = p.executeQuery()) {
                assertThat(r.next()).isTrue();
                return new Row(r.getString(1), r.getLong(2), r.getTimestamp(3), r.getTimestamp(4));
            }
        }
    }
}
