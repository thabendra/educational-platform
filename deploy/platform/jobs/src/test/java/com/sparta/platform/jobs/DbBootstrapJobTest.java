package com.sparta.platform.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.startupcheck.OneShotStartupCheckStrategy;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * PLT-11 AC-9: the db-bootstrap Job run twice against two PostgreSQL containers standing in for the RDS instances
 * core and social. The Job runs in its own image (the pinned postgres of versions.env) as user 70, with its inputs
 * at the paths the Job mounts them: the ConfigMap (script, shared SQL, instances) and the Secret (one file per key).
 *
 * <p>Like the RDS master user, the Job's master is no superuser: LOGIN CREATEDB CREATEROLE only. The checks run as
 * the container's real superuser, or as each service user with its own password.
 */
class DbBootstrapJobTest {

    private static final Path JOB_DIR = Path.of(System.getProperty("sparta.job.dir"));
    private static final Path LOCAL_DIR = Path.of(System.getProperty("sparta.local.dir"));
    private static final Path SQL_DIR = Path.of(System.getProperty("sparta.sql.dir"));
    private static final String IMAGE = pinnedImage("POSTGRES_IMAGE");

    private static final String SUPERUSER_PASSWORD = "superuser-pw";
    private static final String MASTER = "sparta_master";
    private static final String MASTER_PASSWORD = "master-pw-0123456789";
    private static final Map<String, List<String>> INSTANCES = Map.of(
            "core", List.of("account", "video"),
            "social", List.of("engagement", "chat", "notification"));

    private static final Network NETWORK = Network.newNetwork();
    private static final Map<String, PostgreSQLContainer> DB = new LinkedHashMap<>();
    private static final List<String> LOGS = new ArrayList<>();
    private static Map<String, List<String>> afterFirstRun;
    private static Map<String, List<String>> afterSecondRun;

    @BeforeAll
    static void runTheJobTwice() throws Exception {
        for (String instance : List.of("core", "social")) {
            PostgreSQLContainer db = new PostgreSQLContainer(
                    DockerImageName.parse(IMAGE).asCompatibleSubstituteFor("postgres"))
                    .withUsername("postgres").withPassword(SUPERUSER_PASSWORD).withDatabaseName("postgres")
                    .withNetwork(NETWORK).withNetworkAliases("sparta-" + instance);
            db.start();
            DB.put(instance, db);
            run(instance, "postgres", "postgres", SUPERUSER_PASSWORD,
                    "CREATE ROLE " + MASTER + " LOGIN CREATEDB CREATEROLE PASSWORD '" + MASTER_PASSWORD + "'");
        }

        LOGS.add(runJob(secrets()));
        assertThat(LOGS.get(0)).as("first run").contains("exit=0");
        afterFirstRun = snapshot();
        // Between the runs the account migrator creates a table, as its Flyway migration would.
        run("core", "account", "account_migrator", password("account", "migrator"),
                "CREATE TABLE note (id bigserial PRIMARY KEY, body text NOT NULL)");
        run("core", "account", "account_migrator", password("account", "migrator"),
                "INSERT INTO note (body) VALUES ('kept')");
        LOGS.add(runJob(secrets()));
        assertThat(LOGS.get(1)).as("second run").contains("exit=0");
        afterSecondRun = snapshot();
    }

    @AfterAll
    static void stop() {
        DB.values().forEach(PostgreSQLContainer::stop);
        NETWORK.close();
    }

    @Test
    void bothRunsSucceedAndNameEveryDatabase() {
        for (String log : LOGS) {
            assertThat(log).contains("exit=0");
            INSTANCES.forEach((instance, databases) -> databases.forEach(svc -> assertThat(log)
                    .contains("db-bootstrap: " + instance + ": database " + svc + " with users " + svc + "_app and "
                            + svc + "_migrator is ready")));
        }
    }

    @Test
    void fiveDatabasesOnTheirInstancesOwnedByTheirMigrators() throws SQLException {
        int count = 0;
        for (Map.Entry<String, List<String>> instance : INSTANCES.entrySet()) {
            List<String> rows = query(instance.getKey(), "postgres", "postgres", SUPERUSER_PASSWORD,
                    "SELECT datname || ' ' || pg_get_userbyid(datdba) FROM pg_database"
                            + " WHERE datname NOT IN ('postgres', 'template0', 'template1') ORDER BY 1");
            assertThat(rows).as(instance.getKey()).containsExactlyInAnyOrderElementsOf(
                    instance.getValue().stream().map(svc -> svc + " " + svc + "_migrator").toList());
            count += rows.size();
        }
        assertThat(count).isEqualTo(5);
    }

    @Test
    void tenUsersWithNoRightsBeyondLoginEachWithItsOwnPassword() throws SQLException {
        int count = 0;
        for (Map.Entry<String, List<String>> instance : INSTANCES.entrySet()) {
            List<String> rows = query(instance.getKey(), "postgres", "postgres", SUPERUSER_PASSWORD,
                    "SELECT rolname || ' ' || rolcanlogin || rolsuper || rolcreatedb || rolcreaterole || rolbypassrls"
                            + " FROM pg_roles WHERE rolname LIKE '%\\_app' OR rolname LIKE '%\\_migrator' ORDER BY 1");
            List<String> expected = new ArrayList<>();
            for (String svc : instance.getValue()) {
                expected.add(svc + "_app truefalsefalsefalsefalse");
                expected.add(svc + "_migrator truefalsefalsefalsefalse");
                for (String user : List.of("app", "migrator")) {
                    connect(instance.getKey(), svc, svc + "_" + user, password(svc, user)).close();
                }
            }
            assertThat(rows).as(instance.getKey()).containsExactlyInAnyOrderElementsOf(expected);
            count += rows.size();
        }
        assertThat(count).isEqualTo(10);
    }

    @Test
    void appUserCannotCreateTables() {   // PLT-02 AC-3
        assertThatThrownBy(() -> run("core", "account", "account_app", password("account", "app"),
                "CREATE TABLE x(id int)"))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("permission denied");
    }

    @Test
    void appUserReadsAndWritesRowsOfMigratorTablesWithNoExtraGrant() throws SQLException {   // PLT-02 AC-4
        try (Connection c = connect("core", "account", "account_app", password("account", "app"));
                Statement s = c.createStatement()) {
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
    void appUserCannotReachAnotherServicesDatabase() {   // PLT-02 AC-5
        assertThatThrownBy(() -> connect("core", "account", "video_app", password("video", "app")).close())
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("permission denied for database");
        assertThatThrownBy(() -> connect("social", "chat", "engagement_app", password("engagement", "app")).close())
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("permission denied for database");
    }

    @Test
    void eachDatabaseHasPgTrgm() throws SQLException {
        for (Map.Entry<String, List<String>> instance : INSTANCES.entrySet()) {
            for (String svc : instance.getValue()) {
                assertThat(query(instance.getKey(), svc, "postgres", SUPERUSER_PASSWORD,
                        "SELECT extname FROM pg_extension WHERE extname = 'pg_trgm'"))
                        .as(svc).containsExactly("pg_trgm");
            }
        }
    }

    @Test
    void theSecondRunChangesNothingAndKeepsTheData() throws SQLException {
        // Roles, memberships, database and schema rights, default privileges and extensions; not the password
        // hashes, which get a new salt each time the same password is set.
        assertThat(afterSecondRun).isEqualTo(afterFirstRun);
        assertThat(query("core", "account", "account_app", password("account", "app"),
                "SELECT body FROM note WHERE body = 'kept'")).containsExactly("kept");
    }

    @Test
    void theLogNeverShowsAPassword() {
        for (String log : LOGS) {
            assertThat(log).doesNotContain(MASTER_PASSWORD);
            secrets().forEach((key, value) -> {
                if (key.endsWith("password")) {
                    assertThat(log).as(key).doesNotContain(value);
                }
            });
        }
    }

    @Test
    void aMissingSecretStopsTheJobAndNamesIt() {
        Map<String, String> secrets = secrets();
        secrets.remove("chat.app-password");
        String log = runJob(secrets);
        assertThat(log).contains("secret chat.app-password is missing").doesNotContain("exit=0");
    }

    // ── The Job. ───────────────────────────────────────────────────────────────────────────────────────────────

    /** The Secret db-bootstrap as External Secrets writes it: one key per file, the value without a newline. */
    private static Map<String, String> secrets() {
        Map<String, String> secrets = new LinkedHashMap<>();
        INSTANCES.forEach((instance, databases) -> {
            secrets.put(instance + ".master-username", MASTER);
            secrets.put(instance + ".master-password", MASTER_PASSWORD);
            for (String svc : databases) {
                secrets.put(svc + ".app-password", password(svc, "app"));
                secrets.put(svc + ".migrator-password", password(svc, "migrator"));
            }
        });
        return secrets;
    }

    private static String password(String svc, String user) {
        return svc + "-" + user + "-pw-" + Integer.toHexString((svc + user).hashCode());
    }

    /** Runs the Job's container to its end and returns its output, with its exit code as the last line. */
    private static String runJob(Map<String, String> secrets) {
        StringBuilder instances = new StringBuilder();
        INSTANCES.forEach((instance, databases) -> instances.append(instance).append(" sparta-").append(instance)
                .append(" 5432 ").append(String.join(",", databases)).append('\n'));
        try (GenericContainer<?> job = new GenericContainer<>(DockerImageName.parse(IMAGE))) {
            job.withNetwork(NETWORK)
                    .withCreateContainerCmdModifier(cmd -> cmd.withUser("70:70"))
                    .withEnv("PGSSLMODE", "disable")   // RDS: require (db-bootstrap.yaml); these containers have no TLS
                    .withEnv("WAIT_SECONDS", "30")
                    .withCopyFileToContainer(MountableFile.forHostPath(JOB_DIR.resolve("db-bootstrap.sh"), 0444),
                            "/sparta/job/db-bootstrap.sh")
                    .withCopyFileToContainer(MountableFile.forHostPath(SQL_DIR.resolve("bootstrap-databases.sql"), 0444),
                            "/sparta/job/bootstrap-databases.sql")
                    .withCopyToContainer(Transferable.of(instances.toString(), 0444), "/sparta/job/instances")
                    .withCommand("sh", "-c", "sh /sparta/job/db-bootstrap.sh; echo \"exit=$?\"")
                    .withStartupCheckStrategy(new OneShotStartupCheckStrategy().withTimeout(Duration.ofMinutes(3)));
            secrets.forEach((key, value) ->
                    job.withCopyToContainer(Transferable.of(value, 0444), "/sparta/secrets/" + key));
            job.start();
            return job.getLogs();
        }
    }

    // ── Checks. ────────────────────────────────────────────────────────────────────────────────────────────────

    private static Map<String, List<String>> snapshot() throws SQLException {
        Map<String, List<String>> state = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> instance : INSTANCES.entrySet()) {
            String name = instance.getKey();
            state.put(name + " roles", query(name, "postgres", "postgres", SUPERUSER_PASSWORD,
                    "SELECT rolname, rolsuper, rolinherit, rolcreaterole, rolcreatedb, rolcanlogin, rolreplication,"
                            + " rolbypassrls, rolconnlimit, rolvaliduntil FROM pg_roles WHERE rolname NOT LIKE 'pg\\_%'"
                            + " ORDER BY rolname"));
            state.put(name + " members", query(name, "postgres", "postgres", SUPERUSER_PASSWORD,
                    "SELECT pg_get_userbyid(roleid), pg_get_userbyid(member), pg_get_userbyid(grantor),"
                            + " admin_option, inherit_option, set_option FROM pg_auth_members"
                            + " WHERE pg_get_userbyid(roleid) NOT LIKE 'pg\\_%' ORDER BY 1, 2, 3"));
            state.put(name + " databases", query(name, "postgres", "postgres", SUPERUSER_PASSWORD,
                    "SELECT datname, pg_get_userbyid(datdba), datacl::text FROM pg_database ORDER BY datname"));
            for (String svc : instance.getValue()) {
                state.put(svc + " schema", query(name, svc, "postgres", SUPERUSER_PASSWORD,
                        "SELECT nspname, pg_get_userbyid(nspowner), nspacl::text FROM pg_namespace"
                                + " WHERE nspname = 'public'"));
                state.put(svc + " default privileges", query(name, svc, "postgres", SUPERUSER_PASSWORD,
                        "SELECT pg_get_userbyid(defaclrole), defaclnamespace::regnamespace::text, defaclobjtype,"
                                + " defaclacl::text FROM pg_default_acl ORDER BY 1, 2, 3"));
                state.put(svc + " extensions", query(name, svc, "postgres", SUPERUSER_PASSWORD,
                        "SELECT extname, extversion, pg_get_userbyid(extowner) FROM pg_extension ORDER BY 1"));
            }
        }
        return state;
    }

    private static Connection connect(String instance, String database, String user, String password)
            throws SQLException {
        PostgreSQLContainer db = DB.get(instance);
        Properties props = new Properties();
        props.setProperty("user", user);
        props.setProperty("password", password);
        String url = "jdbc:postgresql://" + db.getHost() + ":" + db.getMappedPort(5432) + "/" + database;
        return DriverManager.getConnection(url, props);
    }

    private static void run(String instance, String database, String user, String password, String sql)
            throws SQLException {
        try (Connection c = connect(instance, database, user, password); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    /** Each row as its columns joined by " | ". */
    private static List<String> query(String instance, String database, String user, String password, String sql)
            throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Connection c = connect(instance, database, user, password); Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(sql)) {
            ResultSetMetaData meta = rs.getMetaData();
            while (rs.next()) {
                List<String> columns = new ArrayList<>();
                for (int i = 1; i <= meta.getColumnCount(); i++) {
                    columns.add(String.valueOf(rs.getString(i)));
                }
                rows.add(String.join(" | ", columns));
            }
        }
        return rows;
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
