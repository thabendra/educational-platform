package com.sparta.hello;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.sparta.platform.testing.ErrorSchema;

import io.restassured.response.Response;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * AC-2: while PostgreSQL is stopped, liveness and readiness stay 200, the pod keeps serving, a database
 * endpoint answers 503 SERVICE_UNAVAILABLE within 3 s, and it works again once PostgreSQL is back,
 * with no restart of the service. PostgreSQL keeps the same host port across the stop, as a database
 * keeps its address in the cluster.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true",
        "spring.grpc.server.port=0",
        // In the pod the secret is an environment variable; here @ServiceConnection gives the real one.
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
class DatabaseOutageTest {

    private static final int DB_HOST_PORT = freePort();

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = HelloPostgres.create().withCreateContainerCmdModifier(cmd -> cmd.getHostConfig()
            .withPortBindings(new PortBinding(Ports.Binding.bindPort(DB_HOST_PORT), new ExposedPort(5432))));

    @LocalServerPort
    int port;

    @LocalManagementPort
    int managementPort;

    @Test
    void stoppedDatabaseGives503WithoutTouchingTheProbes() throws Exception {
        given().port(port).get("/hello/pings").then().statusCode(200);

        var docker = DockerClientFactory.instance().client();
        docker.stopContainerCmd(db.getContainerId()).exec();
        try {
            for (int i = 0; i < 3; i++) { // the first call meets the closed pooled connections, later ones a refused port
                long start = System.nanoTime();
                Response reply = given().port(port).get("/hello/pings");
                Duration took = Duration.ofNanos(System.nanoTime() - start);

                reply.then().statusCode(503).body("error.code", equalTo("SERVICE_UNAVAILABLE"));
                ErrorSchema.assertValid(reply.asString());
                assertThat(took).isLessThan(Duration.ofSeconds(3));
            }
            given().port(managementPort).get("/actuator/health/liveness").then().statusCode(200);
            given().port(managementPort).get("/actuator/health/readiness").then().statusCode(200);
            given().port(port).get("/hello").then().statusCode(200);
        } finally {
            docker.startContainerCmd(db.getContainerId()).exec();
        }

        awaitPings200(Duration.ofSeconds(30));
    }

    private void awaitPings200(Duration limit) throws InterruptedException {
        long end = System.nanoTime() + limit.toNanos();
        int status = 0;
        while (System.nanoTime() < end) {
            status = given().port(port).get("/hello/pings").statusCode();
            if (status == 200) {
                return;
            }
            Thread.sleep(500);
        }
        throw new AssertionError("Database endpoint did not recover after PostgreSQL came back; last status " + status);
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
