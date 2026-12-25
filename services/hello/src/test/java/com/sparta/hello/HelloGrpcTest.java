package com.sparta.hello;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.util.concurrent.TimeUnit;

import com.sparta.platform.grpc.client.ClusterChannels;

import io.grpc.ConnectivityState;
import io.grpc.ManagedChannel;
import io.restassured.RestAssured;
import io.restassured.response.Response;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * GET /hello/grpc (CON-02 done_when): hello calls its own HelloService through GrpcClients, over a real gRPC
 * connection to its own port (on kind: through the Kubernetes Service and the mesh), and both sides log the same
 * request id.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class HelloGrpcTest {

    private static final String R = "0190f5c2-1d2e-7a3b-8c4d-5e6f7a8b9c0e";
    private static final int GRPC_PORT = freePort();

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = HelloPostgres.create();

    /** The gRPC port is known before start, so hello's client of itself points at it (in the cluster: hello:9090). */
    @DynamicPropertySource
    static void grpc(DynamicPropertyRegistry settings) {
        settings.add("spring.grpc.server.port", () -> GRPC_PORT);
        settings.add("sparta.grpc.targets.hello", () -> "localhost:" + GRPC_PORT);
    }

    @LocalServerPort
    int port;

    @Autowired
    ClusterChannels channels;

    /**
     * hello's channel to itself connects when the client is made, before hello's own gRPC server is up: that first
     * attempt is refused and the channel backs off. Wait until it is connected (in the cluster the target is mostly up).
     */
    @BeforeEach
    void setUp() {
        RestAssured.port = port;
        ManagedChannel channel = channels.apply("hello");
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (channel.getState(true) != ConnectivityState.READY) {
            if (System.nanoTime() > until) {
                throw new AssertionError("hello's channel to itself not ready after 10 s: " + channel.getState(false));
            }
            Thread.onSpinWait();
        }
    }

    @Test
    void helloCallsItsOwnGrpcMethodAndBothSidesLogTheRequestId(CapturedOutput output) {
        Response reply = given().header("X-Request-Id", R).get("/hello/grpc?name=ana");

        reply.then().statusCode(200).body("message", equalTo("Hello, ana"));
        assertThat(reply.jsonPath().getString("servedBy")).isNotBlank();
        assertThat(lineWith(output, "\"hello.grpc_served\"")).contains("\"request_id\":\"" + R + "\"")
                .contains("\"callerHasUser\":false");   // a service passes no user on
        assertThat(lineWith(output, "\"hello.grpc_called\"")).contains("\"request_id\":\"" + R + "\"");
    }

    @Test
    void withoutANameItGreetsSparta() {
        given().get("/hello/grpc").then().statusCode(200).body("message", equalTo("Hello, SPARTA"));
    }

    @Test
    void aBadNameComesBackAsTheServersFieldError() {   // the SPARTA error crosses the call (AC-6) and becomes the reply
        given().queryParam("name", "x".repeat(HelloGrpcService.MAX_NAME + 1)).get("/hello/grpc").then()
                .statusCode(400).body("error.code", equalTo("FIELD_INVALID")).body("error.field", equalTo("name"));
        given().queryParam("name", "   ").get("/hello/grpc").then().statusCode(400)
                .body("error.code", equalTo("FIELD_INVALID"));
    }

    private static String lineWith(CapturedOutput output, String text) {
        return output.getOut().lines().filter(l -> l.contains(text)).findFirst()
                .orElseThrow(() -> new AssertionError("no log line with " + text + " in:\n" + output.getOut()));
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
