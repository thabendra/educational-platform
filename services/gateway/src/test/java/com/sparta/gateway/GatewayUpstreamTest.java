package com.sparta.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.gateway.config.HttpClientProperties;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.github.tomakehurst.wiremock.WireMockServer;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Slow and missing targets (GW-01 AC-5, AC-9), with the real limits: a stub that answers after 12 s, and chat
 * pointed at a port where nothing listens (as when chat is scaled to 0: the connection is refused).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayUpstreamTest {

    static final WireMockServer STUB = new WireMockServer(wireMockConfig().dynamicPort());
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final int SLOW_MS = 12_000;

    @DynamicPropertySource
    static void targets(DynamicPropertyRegistry registry) throws Exception {
        STUB.start();
        for (String target : List.of("account", "video", "graphql", "notification")) {
            registry.add("sparta.gateway.targets." + target, () -> "http://localhost:" + STUB.port());
        }
        int closed;
        try (ServerSocket socket = new ServerSocket(0)) {
            closed = socket.getLocalPort();
        }
        registry.add("sparta.gateway.targets.chat", () -> "http://localhost:" + closed);
    }

    @AfterAll
    static void stopStub() {
        STUB.stop();
    }

    @LocalServerPort
    int port;

    @Autowired
    MeterRegistry meters;

    @Autowired
    HttpClientProperties httpClient;

    final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @BeforeEach
    void reset() {
        STUB.resetAll();
        STUB.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("from the stub")));
        TestTokens.serveKeys(STUB, keys);
    }

    @org.springframework.beans.factory.annotation.Autowired
    JwksKeys keys;

    HttpResponse<String> send(String method, String path) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(60))
                .header("Authorization", TestTokens.bearer());   // GW-02: what reaches a bearer route
        request = method.equals("POST")
                ? request.POST(HttpRequest.BodyPublishers.ofString("{}")).header("Content-Type", "application/json")
                : request.GET();
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @SuppressWarnings("unchecked")
    static String code(HttpResponse<String> reply) {
        return code(reply.body());
    }

    @SuppressWarnings("unchecked")
    static String code(String body) {
        return (String) ((Map<String, Object>) JSON.readValue(body, new TypeReference<Map<String, Object>>() {
        }).get("error")).get("code");
    }

    double upstreamErrors(String route, String kind) {
        Counter counter = meters.find(GatewayErrors.UPSTREAM_ERRORS).tags("route", route, "kind", kind).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void aSlowServiceIsGatewayTimeoutAfterTheRoutesTenSeconds() throws Exception {   // AC-5
        STUB.stubFor(post("/v1/auth/login").willReturn(aResponse().withStatus(200).withFixedDelay(SLOW_MS)));
        double before = upstreamErrors("account.login", "timeout");

        long start = System.nanoTime();
        HttpResponse<String> reply = send("POST", "/v1/auth/login");
        long tookMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(reply.statusCode()).isEqualTo(504);
        assertThat(code(reply)).isEqualTo("GATEWAY_TIMEOUT");
        assertThat(reply.headers().firstValue("X-Request-Id")).isPresent();
        assertThat(tookMs).isBetween(9_500L, 11_500L);
        assertThat(upstreamErrors("account.login", "timeout")).isEqualTo(before + 1);
    }

    @Test
    void completeUploadWaitsItsThirtySeconds() throws Exception {   // AC-5
        STUB.stubFor(post(urlPathMatching("/v1/uploads/[^/]+/complete"))
                .willReturn(aResponse().withStatus(200).withBody("done").withFixedDelay(SLOW_MS)));

        HttpResponse<String> reply = send("POST", "/v1/uploads/0193ab00-0000-7000-8000-000000000001/complete");

        assertThat(reply.statusCode()).isEqualTo(200);
        assertThat(reply.body()).isEqualTo("done");
    }

    @Test
    void connectingGivesUpAfterTheCataloguesTwoSeconds() {
        assertThat(httpClient.getConnectTimeout()).isEqualTo(2000);
        assertThat(httpClient.getResponseTimeout()).isNull();   // per route only
    }

    @Test
    void aServiceThatIsDownIsUnavailableAndTheOthersKeepWorking() throws Exception {   // AC-9
        double before = upstreamErrors("chat.socket", "refused");

        HttpResponse<String> chat = send("GET", "/v1/chat/ws");

        assertThat(chat.statusCode()).isEqualTo(503);
        assertThat(code(chat)).isEqualTo("SERVICE_UNAVAILABLE");
        assertThat(upstreamErrors("chat.socket", "refused")).isEqualTo(before + 1);
        assertThat(send("POST", "/v1/auth/login").statusCode()).isEqualTo(200);
        assertThat(send("POST", "/v1/graphql").statusCode()).isEqualTo(200);
    }

    @Test
    void aSocketUpgradeWhileChatIsDownIsUnavailableBeforeAnyUpgrade() throws Exception {   // GW-04 alternative flow
        double before = upstreamErrors("chat.socket", "refused");

        GatewayRealtimeTest.RawReply reply = GatewayRealtimeTest.rawUpgrade(port, "/v1/chat/ws");

        assertThat(reply.status()).isEqualTo(503);
        assertThat(code(reply.body())).isEqualTo("SERVICE_UNAVAILABLE");
        assertThat(reply.headers()).doesNotContainKey("upgrade");
        assertThat(upstreamErrors("chat.socket", "refused")).isEqualTo(before + 1);
    }

    @Test
    void aServicesOwnErrorPassesThroughUnchanged() throws Exception {
        STUB.stubFor(post("/v1/graphql").willReturn(aResponse().withStatus(503)
                .withHeader("Content-Type", "application/json").withBody("{\"error\":{\"code\":\"GRAPHQL_OWN\"}}")));

        HttpResponse<String> reply = send("POST", "/v1/graphql");

        assertThat(reply.statusCode()).isEqualTo(503);
        assertThat(code(reply)).isEqualTo("GRAPHQL_OWN");
        assertThat(upstreamErrors("graphql.graphql", "refused")).isZero();
    }
}
