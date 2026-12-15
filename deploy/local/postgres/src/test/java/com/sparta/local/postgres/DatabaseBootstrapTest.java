package com.sparta.local.postgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * PLT-02 step 5 and AC-3 to AC-5: the local PostgreSQL started the way compose.yaml starts it
 * (init.sh in /docker-entrypoint-initdb.d, the shared bootstrap SQL, passwords from the environment).
 */
@Testcontainers
class DatabaseBootstrapTest {

    private static final Path LOCAL_DIR = Path.of(System.getProperty("sparta.local.dir"));
    private static final Path SQL_DIR = Path.of(System.getProperty("sparta.sql.dir"));
    private static final String ACCOUNT_APP = "account-app-pw";
    private static final String ACCOUNT_MIGRATOR = "account-migrator-pw";
    private static final String VIDEO_APP = "video-app-pw";

    @Container
    static final PostgreSQLContainer db = new PostgreSQLContainer(
            DockerImageName.parse(pinnedImage("POSTGRES_IMAGE")).asCompatibleSubstituteFor("postgres"))
            .withUsername("postgres").withPassword("superuser-pw").withDatabaseName("postgres")
            .withEnv("SPARTA_DATABASES", "account video")
            .withEnv("ACCOUNT_DB_APP_PASSWORD", ACCOUNT_APP)
            .withEnv("ACCOUNT_DB_MIGRATOR_PASSWORD", ACCOUNT_MIGRATOR)
            .withEnv("VIDEO_DB_APP_PASSWORD", VIDEO_APP)
            .withEnv("VIDEO_DB_MIGRATOR_PASSWORD", "video-migrator-pw")
            .withCopyFileToContainer(MountableFile.forHostPath(LOCAL_DIR.resolve("postgres/init.sh"), 0755),
                    "/docker-entrypoint-initdb.d/10-sparta.sh")
            .withCopyFileToContainer(MountableFile.forHostPath(SQL_DIR.resolve("bootstrap-databases.sql"), 0644),
                    "/sparta/sql/bootstrap-databases.sql");

    @BeforeAll
    static void migratorCreatesATable() throws SQLException {
        try (Connection c = connect("account", "account_migrator", ACCOUNT_MIGRATOR); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS note (id bigserial PRIMARY KEY, body text NOT NULL)");
        }
    }

    @Test
    void appUserCannotCreateTables() {   // AC-3
        assertThatThrownBy(() -> run("account", "account_app", ACCOUNT_APP, "CREATE TABLE x(id int)"))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("permission denied");
    }

    @Test
    void appUserReadsAndWritesRowsOfMigratorTablesWithNoExtraGrant() throws SQLException {   // AC-4
        try (Connection c = connect("account", "account_app", ACCOUNT_APP); Statement s = c.createStatement()) {
            s.execute("INSERT INTO note (body) VALUES ('first')");
            s.execute("UPDATE note SET body = 'changed' WHERE body = 'first'");
            try (ResultSet rs = s.executeQuery("SELECT count(*) FROM note WHERE body = 'changed'")) {
                rs.next();
                assertThat(rs.getInt(1)).isPositive();
            }
            s.execute("DELETE FROM note WHERE body = 'changed'");
        }
    }

    @Test
    void appUserCannotReachAnotherServicesDatabase() {   // AC-5
        assertThatThrownBy(() -> connect("account", "video_app", VIDEO_APP).close())
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("permission denied for database");
    }

    @Test
    void appUserCannotTruncateCreateSchemasOrTempTables() {
        assertThatThrownBy(() -> run("account", "account_app", ACCOUNT_APP, "TRUNCATE note"))
                .hasMessageContaining("permission denied");
        assertThatThrownBy(() -> run("account", "account_app", ACCOUNT_APP, "CREATE SCHEMA mine"))
                .hasMessageContaining("permission denied");
        assertThatThrownBy(() -> run("account", "account_app", ACCOUNT_APP, "CREATE TEMP TABLE t(id int)"))
                .hasMessageContaining("permission denied");
    }

    @Test
    void eachDatabaseHasPgTrgm() throws SQLException {
        for (String svc : new String[] {"account", "video"}) {
            try (Connection c = connect(svc, "postgres", "superuser-pw"); Statement s = c.createStatement();
                    ResultSet rs = s.executeQuery("SELECT count(*) FROM pg_extension WHERE extname = 'pg_trgm'")) {
                rs.next();
                assertThat(rs.getInt(1)).as(svc).isEqualTo(1);
            }
        }
    }

    @Test
    void runningTheBootstrapAgainKeepsDataAndRights() throws Exception {   // up.sh runs it on every start
        run("account", "account_migrator", ACCOUNT_MIGRATOR, "INSERT INTO note (body) VALUES ('kept')");

        ExecResult again = db.execInContainer("bash", "/docker-entrypoint-initdb.d/10-sparta.sh");
        assertThat(again.getExitCode()).as(again.getStderr()).isZero();

        try (Connection c = connect("account", "account_app", ACCOUNT_APP); Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT count(*) FROM note WHERE body = 'kept'")) {
            rs.next();
            assertThat(rs.getInt(1)).isEqualTo(1);
        }
    }

    private static Connection connect(String database, String user, String password) throws SQLException {
        Properties props = new Properties();
        props.setProperty("user", user);
        props.setProperty("password", password);
        String url = "jdbc:postgresql://" + db.getHost() + ":" + db.getMappedPort(5432) + "/" + database;
        return DriverManager.getConnection(url, props);
    }

    private static void run(String database, String user, String password, String sql) throws SQLException {
        try (Connection c = connect(database, user, password); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static String pinnedImage(String key) {
        try {
            return Files.readAllLines(LOCAL_DIR.resolve("versions.env")).stream()
                    .filter(line -> line.startsWith(key + "="))
                    .map(line -> line.substring(key.length() + 1).trim())
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException(key + " is missing from versions.env"));
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read versions.env", e);
        }
    }
}
