package com.sparta.account;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

import com.sparta.account.jwt.TestKeys;
import com.sparta.platform.testing.ErrorSchema;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The copied service starts, is ready, and answers errors in the shared format. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true", // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
class AccountApplicationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @DynamicPropertySource
    static void signingKeys(DynamicPropertyRegistry registry) {   // ACC-01: Account doesn't start without them
        registry.add("sparta.account.jwt.key-set-file", TestKeys::keySetFile);
    }

    @LocalServerPort
    int port;

    @LocalManagementPort
    int managementPort;

    @Test
    void startsAndIsReady() {
        given().port(managementPort).get("/actuator/health/readiness").then().statusCode(200)
                .body("status", equalTo("UP"));
    }

    @Test
    void unknownPathIsAnErrorInTheSharedFormat() {
        String body = given().port(port).get("/no-such-path").then().statusCode(404)
                .header("Cache-Control", "no-store")
                .body("error.code", equalTo("NOT_FOUND")).extract().asString();
        ErrorSchema.assertValid(body);
    }
}
