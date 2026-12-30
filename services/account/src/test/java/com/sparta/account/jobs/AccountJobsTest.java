package com.sparta.account.jobs;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItems;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.account.jwt.TestKeys;
import com.sparta.account.signup.TestRedis;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.jobs.JobContext;
import com.sparta.platform.jobs.PurgeRegistration;
import com.sparta.platform.jobs.PurgeRunner;
import com.sparta.platform.jobs.testing.PurgeChecks;

/**
 * Account's three retention purges (ACC-23 AC-1 to AC-3) on a whole Account with PostgreSQL migrated by Flyway: run
 * through the platform's PurgeRunner on back-dated rows, each checked by PurgeChecks (an index starts with its time
 * column, newer rows stay), listed at /actuator/jobs on the management port, and safe to run twice (decision D115 a).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
class AccountJobsTest {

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

    static StringRedisTemplate redis;

    @BeforeAll
    static void connectRedis() {
        redis = TestRedis.template(redisContainer);
    }

    @AfterAll
    static void disconnectRedis() {
        ((LettuceConnectionFactory) redis.getConnectionFactory()).destroy();
    }

    @LocalManagementPort
    int managementPort;

    @Autowired
    JdbcTemplate sql;

    @Autowired
    PurgeRunner runner;

    @Autowired
    List<PurgeRegistration> purges;

    UUID admin;
    UUID vendor;
    UUID customer;

    @BeforeEach
    void rows() {
        sql.update("DELETE FROM action_log");
        sql.update("DELETE FROM feedback");
        sql.update("DELETE FROM vendor_invites");
        sql.update("DELETE FROM outbox");
        sql.update("DELETE FROM users");
        admin = user("SUPER_ADMIN");
        vendor = user("VENDOR");
        customer = user("CUSTOMER");
    }

    // ── AC-1: the action log, 1 year ────────────────────────────────────────────────────────────────

    @Test
    void ac1_onlyTheActionLogRowOlderThanAYearIsDeleted() {
        UUID old = actionLog(Duration.ofDays(366));
        UUID young = actionLog(Duration.ofDays(364));

        assertThat(run(AccountJobs.ACTION_LOG)).isEqualTo(1);

        assertThat(ids("action_log")).containsExactly(young).doesNotContain(old);
    }

    // ── AC-2: feedback, 1 year ──────────────────────────────────────────────────────────────────────

    @Test
    void ac2_feedbackOlderThanAYearIsDeleted_newOrReviewed_aYoungerOneStays() {
        feedback(Duration.ofDays(366), "NEW");
        feedback(Duration.ofDays(400), "REVIEWED");
        UUID young = feedback(Duration.ofDays(364), "REVIEWED");

        assertThat(run(AccountJobs.FEEDBACK)).isEqualTo(2);

        assertThat(ids("feedback")).containsExactly(young);
    }

    // ── AC-3: invite links, 30 days after the last change, never a SENT one ─────────────────────────

    @Test
    void ac3_usedAndExpiredLinksOlderThan30DaysGo_aSentOneStays_soDoesAYoungerUsedOne() {
        invite(Duration.ofDays(31), "USED");
        invite(Duration.ofDays(31), "EXPIRED");
        UUID sent = invite(Duration.ofDays(31), "SENT");
        UUID young = invite(Duration.ofDays(29), "USED");

        assertThat(run(AccountJobs.INVITES)).isEqualTo(2);

        assertThat(ids("vendor_invites")).containsExactlyInAnyOrder(sent, young);
    }

    @Test
    void aSecondRunDeletesNothing() {
        actionLog(Duration.ofDays(366));
        feedback(Duration.ofDays(366), "NEW");
        invite(Duration.ofDays(31), "EXPIRED");
        for (String job : List.of(AccountJobs.ACTION_LOG, AccountJobs.FEEDBACK, AccountJobs.INVITES)) {
            assertThat(run(job)).as(job).isEqualTo(1);
        }

        for (String job : List.of(AccountJobs.ACTION_LOG, AccountJobs.FEEDBACK, AccountJobs.INVITES)) {
            assertThat(run(job)).as(job + " again").isZero();
        }
    }

    // ── the platform's checks and the jobs list ─────────────────────────────────────────────────────

    @Test
    void eachAccountPurgeHasAnIndexOnItsTimeColumn_andKeepsNewerRows() {
        Map<String, Consumer<Duration>> writers = Map.of(
                "action_log", this::actionLog,
                "feedback", age -> feedback(age, "REVIEWED"),
                "vendor_invites", age -> invite(age, "USED"));
        List<PurgeRegistration> mine = purges.stream().filter(p -> writers.containsKey(p.table())).toList();

        assertThat(mine).extracting(PurgeRegistration::name)
                .containsExactlyInAnyOrder(AccountJobs.ACTION_LOG, AccountJobs.FEEDBACK, AccountJobs.INVITES);
        for (PurgeRegistration purge : mine) {
            PurgeChecks.assertIndexed(sql, purge);
            PurgeChecks.assertNewerRowsStay(sql, runner, purge, writers.get(purge.table()));
        }
    }

    @Test
    void theRetentionsAreTheCataloguesDefaults() {
        assertThat(purge(AccountJobs.ACTION_LOG).retention()).isEqualTo(Duration.ofDays(365));
        assertThat(purge(AccountJobs.FEEDBACK).retention()).isEqualTo(Duration.ofDays(365));
        assertThat(purge(AccountJobs.INVITES).retention()).isEqualTo(Duration.ofDays(30));
        assertThat(purge(AccountJobs.INVITES).extraCondition()).isEqualTo("status <> 'SENT'");
    }

    @Test
    void theJobsEndpointListsTheThreePurgesWithTheDailyCron() {
        given().port(managementPort).get("/actuator/jobs").then().statusCode(200)
                .body("name", hasItems(AccountJobs.ACTION_LOG, AccountJobs.FEEDBACK, AccountJobs.INVITES))
                .body("find { it.name == '" + AccountJobs.FEEDBACK + "' }.cron", equalTo("0 0 2 * * *"));
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    private PurgeRegistration purge(String name) {
        return purges.stream().filter(p -> p.name().equals(name)).findFirst().orElseThrow();
    }

    private long run(String name) {
        return runner.run(purge(name), new JobContext() {
            private final AtomicLong rows = new AtomicLong();

            @Override
            public String jobName() {
                return name;
            }

            @Override
            public boolean shouldStop() {
                return false;
            }

            @Override
            public void reportProgress(long done) {
                rows.addAndGet(done);
            }
        });
    }

    private List<UUID> ids(String table) {
        return sql.queryForList("SELECT id FROM " + table, UUID.class);
    }

    private UUID user(String role) {
        UUID id = Ids.newId();
        String email = id.toString().substring(24) + "@example.test";
        switch (role) {
            case "VENDOR" -> sql.update("INSERT INTO users (id, role, status, email, vendor_name) "
                    + "VALUES (?, 'VENDOR', 'ACTIVE', ?, 'Kim Films')", id, email);
            case "CUSTOMER" -> sql.update("INSERT INTO users (id, role, status, email, username, first_name, "
                    + "last_name) VALUES (?, 'CUSTOMER', 'ACTIVE', ?, 'mia_k', 'Mia', 'Kim')", id, email);
            default -> sql.update("INSERT INTO users (id, role, status, email) VALUES (?, ?, 'ACTIVE', ?)", id, role,
                    email);
        }
        return id;
    }

    private UUID actionLog(Duration age) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO action_log (id, actor_id, target_id, target_role, action, created_at) "
                + "VALUES (?, ?, ?, 'VENDOR', 'RENAME_VENDOR', now() - make_interval(secs => ?))",
                id, admin, vendor, (double) age.toSeconds());
        return id;
    }

    private UUID feedback(Duration age, String status) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO feedback (id, customer_id, client_request_id, type, category, severity, title, "
                + "description, status, created_at, updated_at) VALUES (?, ?, ?, 'PROBLEM', 'UPLOAD', 'HIGH', "
                + "'A title', 'A description of twenty or more characters', ?, now() - make_interval(secs => ?), "
                + "now() - make_interval(secs => ?))",
                id, customer, UUID.randomUUID(), status, (double) age.toSeconds(), (double) age.toSeconds());
        return id;
    }

    private UUID invite(Duration age, String status) {
        UUID id = Ids.newId();
        sql.update("INSERT INTO vendor_invites (id, user_id, token_hash, status, expires_at, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, now() - make_interval(secs => ?) + interval '48 hours', "
                + "now() - make_interval(secs => ?), now() - make_interval(secs => ?))",
                id, vendor, UUID.randomUUID().toString().replace("-", "") + "0".repeat(32), status,
                (double) age.toSeconds(), (double) age.toSeconds(), (double) age.toSeconds());
        return id;
    }
}
