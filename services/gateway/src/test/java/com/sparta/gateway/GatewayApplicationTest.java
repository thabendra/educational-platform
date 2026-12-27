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
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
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
