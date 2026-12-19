package com.sparta.hello;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;

import com.sparta.platform.testing.OtelCollector;
import com.sparta.platform.testing.OtelCollector.Item;
import com.sparta.platform.web.RequestIds;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * PLT-08 with the real OpenTelemetry Java agent and the real collector processors (deploy/helm/otel-collector):
 * hello exports traces, metrics and logs; the test reads what the collector would send on. Runs in `agentTest`.
 */
@Tag("agent")
@SpringBootTest(classes = HelloApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.flyway.enabled=true",
                "spring.grpc.server.port=0",
                "management.server.port=0",
                "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
        })
@Testcontainers
class ObservabilityAgentTest {

    private static final Logger LOG = LoggerFactory.getLogger(ObservabilityAgentTest.class);
    private static final String JWT = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.c2lnbmF0dXJl";

    @Container
    static final OtelCollector COLLECTOR = new OtelCollector();

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = HelloPostgres.create();

    @LocalServerPort
    int port;

    @LocalManagementPort
    int managementPort;

    @Test
    void aSecretFieldIsMaskedInTheExportedLog() {                                                       // AC-2
        String marker = UUID.randomUUID().toString();
        LOG.atInfo().addKeyValue("event", "test.masking").addKeyValue("marker", marker)
                .addKeyValue("password", "Secret123").addKeyValue("PassWord", "Secret456")
                .addKeyValue("accessToken", "abc").log("test.masking");

        Item log = COLLECTOR.await(COLLECTOR::logs, l -> marker.equals(l.attributes().get("marker")), "masked log");
        assertThat(log.attributes()).containsEntry("password", "***").containsEntry("accessToken", "***")
                .doesNotContainKey("PassWord");
        assertThat(log.attributes().values()).doesNotContain("Secret123", "Secret456", "abc");
        assertThat(log.resource()).containsEntry("service.name", "hello");
    }

    @Test
    void aRejectedRequestKeepsItsErrorCodeAndRequestId() {                                            // AC-11
        String requestId = RequestIds.newId();
        given().port(port).header(RequestIds.HEADER, requestId)
                .get("/hello/pings/" + UUID.randomUUID()).then().statusCode(404);

        Item log = COLLECTOR.await(COLLECTOR::logs,
                l -> requestId.equals(l.attributes().get("request_id"))
                        && "request.rejected".equals(l.attributes().get("event")), "request.rejected log");
        assertThat(log.attributes()).containsEntry("errorCode", "NOT_FOUND");
        assertThat(log.traceId()).isNotBlank();
        // The same request id is on the server span (sparta.request_id), so log and trace meet.
        Item span = COLLECTOR.await(COLLECTOR::spans,
                s -> requestId.equals(s.attributes().get("sparta.request_id")), "server span");
        assertThat(span.traceId()).isEqualTo(log.traceId());
    }

    @Test
    void jwtsAndEmailsInFreeTextAreRedacted() {                                                          // AC-3
        String requestId = RequestIds.newId();
        MDC.put(RequestIds.MDC_KEY, requestId);
        try {
            LOG.info("test.redaction token {} for ann@example.org with Bearer xyz", JWT);
        } finally {
            MDC.remove(RequestIds.MDC_KEY);
        }

        Item log = COLLECTOR.await(COLLECTOR::logs,
                l -> requestId.equals(l.attributes().get("request_id")), "free-text log");
        assertThat(log.body()).startsWith("test.redaction token [REDACTED] for [REDACTED] with [REDACTED]")
                .doesNotContain(JWT, "ann@example.org", "xyz");
    }

    @Test
    void spansRecordNoHeaderValues() {                                                                  // AC-4
        String requestId = RequestIds.newId();
        given().port(port).header(RequestIds.HEADER, requestId)
                .header("Authorization", "Bearer secret-token-value").header("Cookie", "session=cookie-value")
                .get("/hello").then().statusCode(200);

        Item span = COLLECTOR.await(COLLECTOR::spans,
                s -> requestId.equals(s.attributes().get("sparta.request_id")), "server span");
        assertThat(span.attributes().keySet()).noneMatch(k -> k.startsWith("http.request.header")
                || k.startsWith("http.response.header"));
        assertThat(COLLECTOR.spans()).allSatisfy(s -> assertThat(s.attributes().values())
                .noneMatch(v -> v.contains("secret-token-value") || v.contains("cookie-value")));
    }

    @Test
    void sqlIsRecordedWithoutParameterValues() {                                                        // AC-5
        UUID id = UUID.randomUUID();
        given().port(port).get("/hello/pings/" + id).then().statusCode(404);

        Item select = COLLECTOR.await(COLLECTOR::spans, s -> statement(s).toLowerCase(java.util.Locale.ROOT)
                .matches("(?s)select .*from hello_ping .*where .*"), "SELECT span");
        assertThat(statement(select)).contains("?").doesNotContain(id.toString());
        assertThat(COLLECTOR.spans()).allSatisfy(s -> assertThat(s.attributes().values())
                .noneMatch(v -> v.contains(id.toString()) && !v.startsWith("/hello/pings/")));
    }

    @Test
    void jvmHttpDbPoolAndCustomMetricsArriveWithServiceAndVersion() {                                   // AC-6
        given().port(port).get("/hello/fail").then().statusCode(500);   // counts sparta.errors (Micrometer)

        for (String name : List.of("jvm.memory.used", "http.server.request.duration", "db.client.connections.usage",
                "sparta.errors")) {
            Item point = COLLECTOR.await(COLLECTOR::metrics, m -> name.equals(m.name()), "metric " + name);
            assertThat(point.resource()).as(name).containsEntry("service.name", "hello");
            assertThat(point.attributes()).as(name).containsEntry("service.version", "agent-test");
        }
    }

    @Test
    void healthProbesLeaveNoSpans() {                                                                    // AC-9
        for (int i = 0; i < 5; i++) {
            given().port(managementPort).get("/actuator/health/readiness").then().statusCode(200);
        }
        String requestId = RequestIds.newId();
        given().port(port).header(RequestIds.HEADER, requestId).get("/hello").then().statusCode(200);

        // The request after the probes arrived, so the probes' spans would have arrived too.
        COLLECTOR.await(COLLECTOR::spans, s -> requestId.equals(s.attributes().get("sparta.request_id")), "span");
        assertThat(COLLECTOR.spans()).noneMatch(s -> s.attributes().getOrDefault("url.path", "").startsWith("/actuator"));
    }

    private static String statement(Item span) {
        return span.attributes().getOrDefault("db.query.text", span.attributes().getOrDefault("db.statement", ""));
    }
}
