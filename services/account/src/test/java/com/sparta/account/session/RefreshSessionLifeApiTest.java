package com.sparta.account.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.account.jwt.Role;
import com.sparta.account.jwt.TestKeys;
import com.sparta.account.signup.TestRedis;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.testing.ApiTest;

import io.restassured.RestAssured;
import io.restassured.response.Response;

/**
 * ACC-02 AC-3 and AC-4 over HTTP: a session's life is its Redis key's real TTL (decision D1 a), so this Account runs
 * with sessions of 2 s instead of 30 min (and a 1 s repeat window, which must be shorter). The same rule, scaled.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
        "sparta.account.session.idle-ttl-sec=2",
        "sparta.account.session.refresh-repeat-sec=1",
})
@Testcontainers
class RefreshSessionLifeApiTest {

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

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate sql;

    @Autowired
    SessionService sessions;

    UUID user;

    @BeforeEach
    void aCustomer() {
        user = Ids.newId();
        String name = user.toString().substring(24);   // the random end: a UUIDv7 starts with the time
        sql.update("INSERT INTO users (id, role, status, email, username, first_name, last_name, password_hash) "
                + "VALUES (?, 'CUSTOMER', 'ACTIVE', ?, ?, 'Mia', 'Kim', ?)", user, name + "@example.test",
                "u_" + name, "$argon2id$v=19$m=19456,t=2,p=1$c2FsdA$aGFzaA");
    }

    Response refresh(String token, boolean active) {
        return RestAssured.given().port(port).contentType("application/json")
                .body(java.util.Map.of("refreshToken", token, "active", active)).post("/v1/auth/refresh");
    }

    @Test
    @ApiTest("refresh")
    void ac3_aSessionIdleLongerThanItsLifeIsExpired() throws Exception {   // 31 min of 30, scaled: 2.3 s of 2 s
        Tokens tokens = sessions.create(user, Role.CUSTOMER, false);

        Thread.sleep(2_300);

        RefreshApiTest.assertError(refresh(tokens.refreshToken(), false), 401, "SESSION_EXPIRED", null);
    }

    @Test
    @ApiTest("refresh")
    void ac4_activeRefreshesKeepTheSessionFarBeyondItsLife() throws Exception {   // 2 h of 30 min, scaled: 6 s of 2 s
        String token = sessions.create(user, Role.CUSTOMER, false).refreshToken();

        for (int i = 0; i < 12; i++) {
            Thread.sleep(500);
            Response reply = refresh(token, true);
            assertThat(reply.statusCode()).as("refresh %d", i).isEqualTo(200);
            token = reply.jsonPath().getString("refreshToken");
        }
    }
}
