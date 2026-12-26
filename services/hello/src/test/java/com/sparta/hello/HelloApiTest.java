package com.sparta.hello;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import com.sparta.platform.testing.ErrorSchema;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse.ServingStatus;
import io.grpc.health.v1.HealthGrpc;
import io.grpc.stub.MetadataUtils;
import io.restassured.RestAssured;
import io.restassured.response.Response;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.ApplicationListener;
import org.springframework.grpc.server.lifecycle.GrpcServerStartedEvent;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** API tests of the hello service on real ports (REST Assured), with PostgreSQL in Testcontainers. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true",
        "spring.grpc.server.port=0",
        // In the pod the secret is an environment variable; here @ServiceConnection gives the real one.
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class HelloApiTest {

    private static final String ID = "0190f5c2-1d2e-7a3b-8c4d-5e6f7a8b9c0d";

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = HelloPostgres.create();

    @TestConfiguration
    static class GrpcPort {
        static final AtomicInteger PORT = new AtomicInteger();

        @Bean
        ApplicationListener<GrpcServerStartedEvent> grpcPortListener() {
            return event -> PORT.set(event.getPort());
        }
    }

    @LocalServerPort
    int port;

    @LocalManagementPort
    int managementPort;

    @BeforeEach
    void setUp() {
        RestAssured.port = port;
    }

    @Test
    void helloAnswersWithRequestIdAndNoStore() {
        Response reply = given().get("/hello");
        reply.then().statusCode(200)
                .header("Cache-Control", "no-store")
                .body("message", equalTo("Hello from SPARTA"));
        assertThat(UUID.fromString(reply.header("X-Request-Id")).version()).isEqualTo(7);
        assertThat(reply.jsonPath().getString("time")).endsWith("Z");
    }

    @Test
    void unknownPathIs404WithTheSameRequestId() {
        // AC-3
        Response reply = given().header("X-Request-Id", ID).get("/no-such-path");
        expectError(reply, 404, "NOT_FOUND");
        reply.then().body("error.requestId", equalTo(ID)).header("X-Request-Id", ID);
    }

    @Test
    void invalidRequestIdIsReplaced() {
        // AC-6
        Response reply = given().header("X-Request-Id", "abc").get("/hello");
        assertThat(reply.header("X-Request-Id")).isNotEqualTo("abc");
        assertThat(UUID.fromString(reply.header("X-Request-Id"))).isNotNull();
    }

    @Test
    void wrongMethodIs405WithAllowGet() {
        // AC-12
        Response reply = given().delete("/hello");
        expectError(reply, 405, "METHOD_NOT_ALLOWED");
        reply.then().header("Allow", "GET");
    }

    @Test
    void unknownFieldInARestBodyIs400NamingIt() {
        Response reply = given().contentType("application/json").body("{\"note\":\"hi\",\"color\":\"red\"}")
                .post("/hello/pings");
        expectError(reply, 400, "FIELD_INVALID");
        reply.then().body("error.field", equalTo("color"));
    }

    @Test
    void notJsonIs400WithNullField() {
        Response reply = given().contentType("application/json").body("{oops").post("/hello/pings");
        expectError(reply, 400, "FIELD_INVALID");
        reply.then().body("error", hasKey("field")).body("error.field", nullValue());
    }

    @Test
    void aBodyThatIsNotJsonIs415() {
        // CON-04 AC-9: text, a form post and JSON in another charset never reach the controller
        expectError(given().contentType("text/plain").body("{\"note\":\"hi\"}").post("/hello/pings"),
                415, "UNSUPPORTED_MEDIA_TYPE");
        expectError(given().contentType("application/x-www-form-urlencoded").body("note=hi").post("/hello/pings"),
                415, "UNSUPPORTED_MEDIA_TYPE");
        expectError(given().contentType("application/json; charset=ISO-8859-1").body("{\"note\":\"hi\"}")
                .post("/hello/pings"), 415, "UNSUPPORTED_MEDIA_TYPE");
    }

    @Test
    void jsonInUtf8IsAccepted() {
        given().contentType("application/json; charset=UTF-8").body("{\"note\":\"café\"}").post("/hello/pings")
                .then().statusCode(201).body("note", equalTo("café"));
    }

    @Test
    void textIsTrimmedAndAControlCharacterIsRefused() {
        // CON-04 AC-6
        String id = given().contentType("application/json").body("{\"note\":\"  Ann  \"}").post("/hello/pings")
                .then().statusCode(201).body("note", equalTo("Ann")).extract().path("id");
        given().get("/hello/pings/" + id).then().statusCode(200).body("note", equalTo("Ann"));

        Response refused = given().contentType("application/json").body("{\"note\":\"  Ann\\u0007  \"}")
                .post("/hello/pings");
        expectError(refused, 400, "FIELD_INVALID");
        refused.then().body("error.field", equalTo("note"));
    }

    @Test
    void twoMegabyteBodyIs413() {
        // AC-5
        String big = "{\"note\":\"" + "a".repeat(2 * 1024 * 1024) + "\"}";
        expectError(given().contentType("application/json").body(big).post("/hello/pings"), 413, "PAYLOAD_TOO_LARGE");
    }

    @Test
    void twoMegabyteChunkedBodyIs413() throws Exception {
        byte[] big = ("{\"note\":\"" + "a".repeat(2 * 1024 * 1024) + "\"}").getBytes();
        HttpResponse<String> reply = HttpClient.newHttpClient().send(HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/hello/pings"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(big)))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(reply.statusCode()).isEqualTo(413);
        assertThat(reply.body()).contains("\"code\":\"PAYLOAD_TOO_LARGE\"");
        ErrorSchema.assertValid(reply.body());
    }

    @Test
    void failingEndpointIs500WithCatalogueTextAndErrorLog(CapturedOutput output) {
        // AC-4
        Response reply = given().header("X-Request-Id", ID).get("/hello/fail");
        expectError(reply, 500, "INTERNAL_ERROR");
        assertThat(reply.asString()).doesNotContain("on purpose").doesNotContain("Exception").doesNotContain("at com.");
        assertThat(output.getOut()).contains("\"level\":\"ERROR\"").contains("\"request_id\":\"" + ID + "\"")
                .contains("\"event\":\"request.failed\"").contains("hello/fail was called on purpose")
                .contains("at com.sparta.hello.HelloController.fail");
    }

    @Test
    void pingsAreStoredInPostgres() {
        int before = given().get("/hello/pings").then().statusCode(200).extract().path("count");
        given().contentType("application/json").body("{\"note\":\"hi\"}").post("/hello/pings")
                .then().statusCode(201).body("note", equalTo("hi"));
        given().get("/hello/pings").then().statusCode(200).body("count", equalTo(before + 1));
    }

    @Test
    void aPingSentTwiceWithTheSameKeyIsSavedOnceAndAnsweredTheSame() {                    // CON-04 AC-1
        String key = UUID.randomUUID().toString();
        int before = given().get("/hello/pings").then().statusCode(200).extract().path("count");

        String first = given().contentType("application/json").header("Idempotency-Key", key)
                .body("{\"note\":\"once\"}").post("/hello/pings").then().statusCode(201).extract().asString();
        String second = given().contentType("application/json").header("Idempotency-Key", key)
                .body("{\"note\":\"once\"}").post("/hello/pings").then().statusCode(201).extract().asString();

        assertThat(second).isEqualTo(first);
        given().get("/hello/pings").then().statusCode(200).body("count", equalTo(before + 1));
    }

    @Test
    void theSameKeyWithAnotherNoteIs409KeyReused() {                                         // CON-04 AC-2
        String key = UUID.randomUUID().toString();
        given().contentType("application/json").header("Idempotency-Key", key).body("{\"note\":\"one\"}")
                .post("/hello/pings").then().statusCode(201);
        int before = given().get("/hello/pings").then().statusCode(200).extract().path("count");

        expectError(given().contentType("application/json").header("Idempotency-Key", key)
                .body("{\"note\":\"two\"}").post("/hello/pings"), 409, "IDEMPOTENCY_KEY_REUSED");
        given().get("/hello/pings").then().statusCode(200).body("count", equalTo(before));
    }

    @Test
    void aKeyThatIsNotAUuidIs400FieldInvalid() {
        Response reply = given().contentType("application/json").header("Idempotency-Key", "abc")
                .body("{\"note\":\"x\"}").post("/hello/pings");

        expectError(reply, 400, "FIELD_INVALID");
        reply.then().body("error.field", equalTo("Idempotency-Key"));
    }

    @Test
    void withoutAKeyEveryPingIsSavedAsBefore() {         // the key is optional on hello's pings
        int before = given().get("/hello/pings").then().statusCode(200).extract().path("count");

        for (int i = 0; i < 2; i++) {
            given().contentType("application/json").body("{\"note\":\"again\"}").post("/hello/pings")
                    .then().statusCode(201);
        }

        given().get("/hello/pings").then().statusCode(200).body("count", equalTo(before + 2));
    }

    @Test
    void probesAndInfoAreOnTheManagementPortOnly() {
        given().port(managementPort).get("/actuator/health/liveness").then().statusCode(200).body("status", equalTo("UP"));
        given().port(managementPort).get("/actuator/health/readiness").then().statusCode(200).body("status", equalTo("UP"));
        given().port(managementPort).get("/actuator/health").then().statusCode(200)
                .body("$", not(hasKey("components")));
        given().port(managementPort).get("/actuator/info").then().statusCode(200)
                .body("build.name", equalTo("hello"))
                .body("build.version", equalTo("0.1.0"))
                .body("build", hasKey("commitId"));
        expectError(given().get("/actuator/health"), 404, "NOT_FOUND");
        given().port(managementPort).get("/actuator/env").then().statusCode(404);
    }

    @Test
    void openApiIsGeneratedOnTheManagementPort() {
        given().port(managementPort).get("/v3/api-docs").then().statusCode(200)
                .body("paths", hasKey("/hello"))
                .body("paths", hasKey("/hello/pings"));
        expectError(given().get("/v3/api-docs"), 404, "NOT_FOUND");
    }

    @Test
    void grpcHealthIsServingAndAcceptsARequestId() {
        ManagedChannel channel = ManagedChannelBuilder.forAddress("localhost", GrpcPort.PORT.get()).usePlaintext().build();
        try {
            Metadata metadata = new Metadata();
            metadata.put(Metadata.Key.of("x-request-id", Metadata.ASCII_STRING_MARSHALLER), ID);
            var health = HealthGrpc.newBlockingStub(channel)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata));
            assertThat(health.check(HealthCheckRequest.getDefaultInstance()).getStatus())
                    .isEqualTo(ServingStatus.SERVING);
        } finally {
            channel.shutdownNow();
        }
    }

    private static void expectError(Response reply, int status, String code) {
        reply.then().statusCode(status)
                .contentType("application/json")
                .header("Cache-Control", "no-store")
                .body("error.code", equalTo(code))
                .body("error.requestId", equalTo(reply.header("X-Request-Id")));
        ErrorSchema.assertValid(reply.asString());
    }
}
