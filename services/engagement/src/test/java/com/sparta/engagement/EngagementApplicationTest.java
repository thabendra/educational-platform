package com.sparta.engagement;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

import java.time.Duration;
import java.util.regex.Pattern;

import com.sparta.platform.testing.ErrorSchema;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The copied service starts, is ready, and answers errors in the shared format. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true", // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@Import(TestSync.class)
class EngagementApplicationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @Container
    static LocalStackContainer aws = TestAws.create();

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        TestAws.settings(registry, aws);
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

    /**
     * The empty copies' resyncs ran at start-up and show in the job list exactly as smoke/smoke.sh looks for them (the
     * same pattern: name, cron, then a lastSuccessAt that is a time).
     */
    @Test
    void bothCopyResyncsRanAtStartUp_asTheSmokeLooksForThem() throws InterruptedException {
        for (String job : new String[] {"engagement.resync-user-copy", "engagement.resync-video-copy"}) {
            Pattern smoke = Pattern.compile("\"name\":\"" + job + "\",\"cron\":\"[^\"]*\",\"lastSuccessAt\":\"");
            long end = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            String jobs = "";
            while (System.nanoTime() < end) {
                jobs = given().port(managementPort).get("/actuator/jobs").then().statusCode(200).extract().asString();
                if (smoke.matcher(jobs).find()) {
                    break;
                }
                Thread.sleep(200);
            }
            assertThat(jobs).containsPattern(smoke);
        }
    }
}
