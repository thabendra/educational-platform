package com.sparta.hello;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.notNullValue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import io.restassured.RestAssured;
import io.restassured.builder.ResponseBuilder;
import io.restassured.response.Response;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.platform.jobs.PurgeRegistration;
import com.sparta.platform.jobs.PurgeRunner;
import com.sparta.platform.jobs.testing.PurgeChecks;

/**
 * PLT-07 in a real service: hello with platform-jobs, real PostgreSQL migrated by Flyway (db/common,
 * db/jobs, db/migration), real HTTP on the management port.
 */
@SpringBootTest(classes = HelloApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.flyway.enabled=true",
                "spring.grpc.server.port=0",
                "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
        })
@Testcontainers
class HelloJobsTest {

    private static final String JOB = "hello.purge-test";

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = HelloPostgres.create();

    @LocalManagementPort
    int managementPort;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    PurgeRunner purgeRunner;

    @Autowired
    List<PurgeRegistration> purges;

    /**
     * How to write one valid row of each purged table with a given age. A new purge in hello needs its
     * table here, otherwise {@link #everyPurgeHasAnIndexAndKeepsNewerRows} fails.
     */
    private Map<String, Consumer<Duration>> rowWriters() {
        return Map.of("hello_ping", this::insertPing, "idempotency_record", this::insertIdempotencyRecord);
    }

    /** platform-web's idempotency_record (CON-04), purged by hello.purge-idempotency after 24 h. */
    private void insertIdempotencyRecord(Duration age) {
        jdbc.update("INSERT INTO idempotency_record (scope, owner, idem_key, request_hash, status, created_at)"
                + " VALUES ('hello.test', 'owner', ?, ?, 'DONE', now() - make_interval(secs => ?))",
                UUID.randomUUID(), "0".repeat(64), (double) age.toSeconds());
    }

    private void insertPing(Duration age) {
        jdbc.update("INSERT INTO hello_ping (id, note, created_at) VALUES (?, 'test', now() - make_interval(secs => ?))",
                UUID.randomUUID(), (double) age.toSeconds());
    }

    @BeforeEach
    void setUp() {
        RestAssured.port = managementPort;
        jdbc.execute("TRUNCATE hello_ping, job_lock, idempotency_record");
    }

    @Test
    void flywayCreatedTheJobLockTableFromTheJobsLibrary() {
        List<String> versions = jdbc.queryForList(
                "SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank", String.class);
        assertThat(versions).containsSubsequence("0.1", "0.5", "1", "2", "3");
    }

    @Test
    void theJobsEndpointListsThePurgeWithItsDailyCron() {
        given().get("/actuator/jobs").then().statusCode(200)
                .body("name", hasItem(JOB))
                .body("find { it.name == '" + JOB + "' }.cron", equalTo("0 0 2 * * *"))
                .body("find { it.name == '" + JOB + "' }.runningOn", equalTo(null));
    }

    @Test
    void aManualRunAnswers202AndDeletesOnlyThePingsOlderThanTheRetention() throws Exception {
        for (int i = 0; i < 3; i++) {
            insertPing(Duration.ofDays(40));
        }
        insertPing(Duration.ofDays(29));
        insertPing(Duration.ofDays(1));

        post("/actuator/jobs/" + JOB + "/run").then().statusCode(202)
                .body("job", equalTo(JOB)).body("status", equalTo("started"));

        waitForSuccess();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM hello_ping", Long.class)).isEqualTo(2);
        given().get("/actuator/jobs").then().statusCode(200)
                .body("find { it.name == '" + JOB + "' }.lastSuccessAt", notNullValue());
    }

    @Test
    void aManualRunWhileAnotherPodHoldsTheJobAnswers409() {                                   // AC-9
        jdbc.update("INSERT INTO job_lock (name, locked_until, locked_by, locked_at) "
                + "VALUES (?, now() + interval '1 minute', 'hello-other-pod', now())", JOB);

        post("/actuator/jobs/" + JOB + "/run").then().statusCode(409)
                .body("error.code", equalTo("JOB_RUNNING"))
                .body("error.message", equalTo("This job is already running."));
        given().get("/actuator/jobs").then()
                .body("find { it.name == '" + JOB + "' }.runningOn", equalTo("hello-other-pod"));
    }

    @Test
    void anUnknownJobAnswers404InTheErrorBody() {
        post("/actuator/jobs/hello.nope/run").then().statusCode(404)
                .body("error.code", equalTo("NOT_FOUND"));
    }

    @Test
    void theJobsEndpointIsNotOnThePublicPort(@LocalServerPort int port) {
        given().port(port).get("/actuator/jobs").then().statusCode(404);
    }

    @Test
    void everyPurgeHasAnIndexAndKeepsNewerRows() {                                            // AC-11
        assertThat(purges).extracting(PurgeRegistration::name).contains(JOB);
        for (PurgeRegistration purge : purges) {
            Consumer<Duration> writer = rowWriters().get(purge.table());
            assertThat(writer).as("a row writer for table %s of purge %s", purge.table(), purge.name()).isNotNull();
            PurgeChecks.assertIndexed(jdbc, purge);
            PurgeChecks.assertNewerRowsStay(jdbc, purgeRunner, purge, writer);
        }
    }

    /**
     * POST with no body and no Content-Type, exactly like the spec's {@code curl -X POST .../run}
     * (REST-assured would add a text/plain Content-Type, which the actuator refuses with 415).
     */
    private Response post(String path) {
        try {
            var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + path))
                    .POST(HttpRequest.BodyPublishers.noBody()).build();
            try (var client = HttpClient.newHttpClient()) {
                var reply = client.send(request, HttpResponse.BodyHandlers.ofString());
                return new ResponseBuilder().setStatusCode(reply.statusCode())
                        .setContentType(reply.headers().firstValue("Content-Type").orElse("application/json"))
                        .setBody(reply.body()).build();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private void waitForSuccess() throws InterruptedException {
        long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM job_lock WHERE name = ? AND last_success_at IS NOT NULL)",
                Boolean.class, JOB))) {
            assertThat(System.nanoTime()).as("the purge finished within 10 s").isLessThan(end);
            Thread.sleep(50);
        }
    }
}
