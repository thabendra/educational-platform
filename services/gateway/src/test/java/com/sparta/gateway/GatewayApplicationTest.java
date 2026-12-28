package com.sparta.gateway;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.web.server.reactive.context.ReactiveWebServerApplicationContext;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.util.ClassUtils;

/** The gateway starts as a WebFlux app with the platform's settings, probes and JSON logs, and no database. */
// No Redis at all on port 1: the gateway still starts and is healthy (GW-03: the limits then run in memory).
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "spring.data.redis.port=1")
@ExtendWith(OutputCaptureExtension.class)
class GatewayApplicationTest {

    @LocalManagementPort
    int managementPort;

    @Autowired
    ApplicationContext context;

    @Autowired
    Environment environment;

    @Test
    void startsAndIsReadyAndLive() {
        given().port(managementPort).get("/actuator/health/readiness").then().statusCode(200)
                .body("status", equalTo("UP"));
        given().port(managementPort).get("/actuator/health/liveness").then().statusCode(200)
                .body("status", equalTo("UP"));
    }

    @Test
    void gatewayRedisDownLeavesTheGatewayHealthy() {   // GW-03, NFR-RE-05: no Redis health check
        given().port(managementPort).get("/actuator/health").then().statusCode(200).body("status", equalTo("UP"));
        assertThat(environment.getProperty("management.health.redis.enabled", Boolean.class)).isFalse();
    }

    @Test
    void onlyTheGatewaysOwnRateLimiterRuns() {   // Spring Cloud Gateway's per-route token bucket is off
        assertThat(context.getBeansOfType(RedisRateLimiter.class)).hasSize(1);
        assertThat(context.getBeanNamesForType(
                org.springframework.cloud.gateway.filter.ratelimit.RateLimiter.class)).isEmpty();
    }

    @Test
    void theCatalogueGivesTheRateLimitSettings() {   // GW-03
        assertThat(environment.getProperty("sparta.gateway.rate-limit.per-user-per-min", Integer.class)).isEqualTo(100);
        assertThat(environment.getProperty("sparta.gateway.rate-limit.per-ip-public-per-min", Integer.class))
                .isEqualTo(60);
        assertThat(environment.getProperty("sparta.gateway.rate-limit.redis-timeout-ms", Integer.class)).isEqualTo(50);
        assertThat(environment.getProperty("sparta.account.signup.per-ip-per-min", Integer.class)).isEqualTo(10);
        assertThat(environment.getProperty("sparta.video.stream.per-user-per-min", Integer.class)).isEqualTo(10);
    }

    @Test
    void itIsAWebFluxAppWithoutMvcOrADatabase() {
        assertThat(context).isInstanceOf(ReactiveWebServerApplicationContext.class);
        assertThat(ClassUtils.isPresent("org.springframework.web.servlet.DispatcherServlet", null)).isFalse();
        assertThat(ClassUtils.isPresent("javax.sql.DataSource", null)
                && context.getBeanNamesForType(javax.sql.DataSource.class).length > 0).isFalse();
    }

    @Test
    void theCatalogueGivesTheGatewaySettingsAndThePlatformRules() {
        assertThat(environment.getProperty("sparta.gateway.timeout-ms", Integer.class)).isEqualTo(10_000);
        assertThat(environment.getProperty("sparta.gateway.max-body-bytes", Integer.class)).isEqualTo(1_048_576);
        // The ports the image runs on (a test runs both on random ports).
        assertThat(environment.getProperty("sparta.service.http-port", Integer.class)).isEqualTo(8080);
        assertThat(environment.getProperty("sparta.service.management-port", Integer.class)).isEqualTo(8081);
        assertThat(environment.getProperty("server.shutdown")).isEqualTo("graceful");
    }

    @Test
    void theCatalogueGivesTheTokenCheckSettings() {   // GW-02
        JwtProperties jwt = context.getBean(JwtProperties.class);
        assertThat(jwt.jwt().clockSkewSec()).isEqualTo(5);
        assertThat(jwt.jwt().maxLifetimeSec()).isEqualTo(900);
        assertThat(jwt.jwks().cacheSec()).isEqualTo(300);
        assertThat(jwt.jwks().refreshMinIntervalSec()).isEqualTo(30);
    }

    @Test
    void logsAreTheSharedJsonLine(CapturedOutput output) {
        org.slf4j.LoggerFactory.getLogger(GatewayApplicationTest.class).info("gateway.test_line");

        assertThat(output.getOut().lines().filter(line -> line.contains("gateway.test_line")))
                .singleElement().satisfies(line -> assertThat(line).startsWith("{")
                        .contains("\"service\":\"gateway\"").contains("\"level\":\"INFO\""));
    }
}
