package com.sparta.hello;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import com.sparta.platform.testing.ErrorSchema;

import io.restassured.RestAssured;
import io.restassured.response.Response;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * PLT-03 end to end in hello: real HTTP, real PostgreSQL with db/common, V1 and V2 applied by Flyway.
 * BaseEntity and Ids (AC-2, AC-3), the version check (AC-4), an unhandled constraint (AC-11) and
 * times in JSON (AC-12).
 */
@SpringBootTest(classes = {HelloApplication.class, HelloPingsTest.TestOnly.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
                "spring.flyway.enabled=true",
                "spring.grpc.server.port=0",
                "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
        })
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class HelloPingsTest {

    private static final String REQUEST_ID = "0190f5c2-1d2e-7a3b-8c4d-5e6f7a8b9c0d";
    private static final String UTC_MILLIS = "\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\.\\d{3}Z";

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = HelloPostgres.create();

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        RestAssured.port = port;
    }

    @Test
    void aNewPingHasAVersion7IdVersion0AndTimesFromTheDatabase() {                              // AC-2
        Response created = create("first");

        created.then().statusCode(201).body("note", equalTo("first")).body("version", equalTo(0));
        UUID id = UUID.fromString(created.path("id"));
        assertThat(id.version()).isEqualTo(7);
        assertThat(created.jsonPath().getString("createdAt")).matches(UTC_MILLIS);               // AC-12
        assertThat(created.jsonPath().getString("updatedAt")).isEqualTo(created.jsonPath().getString("createdAt"));
    }

    @Test
    void aChangeRaisesVersionAndTheDatabaseMovesUpdatedAt() throws Exception {                  // AC-3
        Response created = create("before");
        String id = created.path("id");
        Thread.sleep(5);

        Response changed = change(id, "after", 0);

        changed.then().statusCode(200).body("note", equalTo("after")).body("version", equalTo(1))
                .body("createdAt", equalTo(created.path("createdAt")));
        assertThat(Instant.parse(changed.path("updatedAt"))).isAfter(Instant.parse(changed.path("createdAt")));
        given().get("/hello/pings/" + id).then().statusCode(200)
                .body("note", equalTo("after")).body("version", equalTo(1))
                .body("updatedAt", equalTo(changed.path("updatedAt")));
    }

    @Test
    void theSecondOfTwoEditsFromTheSameVersionGets409AndTheFirstChangeStays() {                 // AC-4
        String id = create("original").path("id");
        // Anna and Ben both opened the ping at version 0.

        change(id, "Anna's note", 0).then().statusCode(200).body("version", equalTo(1));
        Response ben = change(id, "Ben's note", 0);

        expectError(ben, 409, "EDIT_CONFLICT");
        ben.then().body("error.message", equalTo("Someone else changed this just now. Reload and try again."));
        given().get("/hello/pings/" + id).then()
                .body("note", equalTo("Anna's note")).body("version", equalTo(1));
    }

    @Test
    void aMissingPingIs404() {
        expectError(given().get("/hello/pings/" + UUID.randomUUID()), 404, "NOT_FOUND");
        expectError(given().contentType("application/json").body(Map.of("note", "x", "version", 0))
                .put("/hello/pings/" + UUID.randomUUID()), 404, "NOT_FOUND");
    }

    @Test
    void anEditWithoutAVersionIsRefused() {
        String id = create("x").path("id");
        Response reply = given().contentType("application/json").body(Map.of("note", "y"))
                .put("/hello/pings/" + id);
        expectError(reply, 400, "FIELD_INVALID");
        reply.then().body("error.field", equalTo("version"));
    }

    @Test
    void anUnhandledConstraintIs500AndOnlyTheLogNamesIt(CapturedOutput output) {               // AC-11
        String id = create("taken").path("id");

        // Through JPA: PostgreSQL → Hibernate → Spring's exception → the starter's handler.
        Response reply = given().header("X-Request-Id", REQUEST_ID).post("/test-only/pings/" + id + "/copy");

        expectError(reply, 500, "INTERNAL_ERROR");
        assertThat(reply.asString()).doesNotContain("hello_ping_pk").doesNotContain("duplicate")
                .doesNotContain("insert").doesNotContain("Exception");
        String log = output.getOut().lines().filter(l -> l.contains("\"event\":\"constraint.unhandled\""))
                .findFirst().orElseThrow(() -> new AssertionError("no constraint.unhandled log:\n" + output.getOut()));
        assertThat(log).contains("\"level\":\"ERROR\"").contains("\"constraint\":\"hello_ping_pk\"")
                .contains("\"request_id\":\"" + REQUEST_ID + "\"");
    }

    @Test
    void theTableFollowsTheSqlConventions() {
        assertThat(jdbc.queryForList("""
                SELECT column_name FROM information_schema.columns
                WHERE table_name = 'hello_ping' ORDER BY ordinal_position""", String.class))
                .containsExactly("id", "note", "created_at", "updated_at", "version");
        assertThat(jdbc.queryForList("""
                SELECT conname FROM pg_constraint WHERE conrelid = 'hello_ping'::regclass ORDER BY conname""",
                String.class)).containsExactly("hello_ping_pk", "hello_ping_version_ck");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM pg_trigger WHERE tgrelid = 'hello_ping'::regclass
                AND tgname = 'hello_ping_set_updated_at'""", Integer.class)).isEqualTo(1);
    }

    private static Response create(String note) {
        return given().contentType("application/json").body(Map.of("note", note)).post("/hello/pings");
    }

    private static Response change(String id, String note, long version) {
        return given().contentType("application/json").body(Map.of("note", note, "version", version))
                .put("/hello/pings/" + id);
    }

    private static void expectError(Response reply, int status, String code) {
        reply.then().statusCode(status).body("error.code", equalTo(code));
        ErrorSchema.assertValid(reply.asString());
    }

    /** Test-only endpoint: saves a second ping with an id that is already taken, as a buggy feature might. */
    @TestConfiguration
    static class TestOnly {

        @Bean
        CopyController copyController(HelloPingRepository pings) {
            return new CopyController(pings);
        }
    }

    @RestController
    static class CopyController {

        private final HelloPingRepository pings;

        CopyController(HelloPingRepository pings) {
            this.pings = pings;
        }

        @PostMapping("/test-only/pings/{id}/copy")
        void copy(@PathVariable UUID id) {
            pings.saveAndFlush(new HelloPing(id, "copy"));
        }
    }
}
