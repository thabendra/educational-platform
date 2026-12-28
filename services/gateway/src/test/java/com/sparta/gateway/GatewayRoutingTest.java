package com.sparta.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * The gateway in front of stub services (A-30): one WireMock server stands in for every target, so a request shows
 * up there exactly as the gateway sent it. AC-1, AC-2, AC-3 and AC-12 of GW-01.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayRoutingTest {

    static final WireMockServer STUB = new WireMockServer(wireMockConfig().dynamicPort());
    static final List<String> TARGETS = List.of("account", "video", "graphql", "chat", "notification");
    static final JsonMapper JSON = JsonMapper.builder().build();

    @BeforeAll
    static void startStub() {
        STUB.start();
    }

    @AfterAll
    static void stopStub() {
        STUB.stop();
    }

    @DynamicPropertySource
    static void targets(DynamicPropertyRegistry registry) {
        STUB.start();   // the properties are read before @BeforeAll
        for (String target : TARGETS) {
            registry.add("sparta.gateway.targets." + target, () -> "http://localhost:" + STUB.port());
        }
    }

    @LocalServerPort
    int port;

    final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void reset() {
        STUB.resetAll();
        STUB.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("from the stub")));
        TestTokens.serveKeys(STUB, keys);
    }

    @org.springframework.beans.factory.annotation.Autowired
    JwksKeys keys;

    HttpResponse<String> send(String method, String rawPath, String body) throws Exception {
        HttpRequest.BodyPublisher publisher = body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body);
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + rawPath))
                .method(method, publisher)
                .header("Authorization", TestTokens.bearer());   // GW-02: what reaches a bearer route; others ignore it
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    Map<String, Object> error(HttpResponse<String> reply) {
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) JSON.readValue(reply.body(),
                new TypeReference<Map<String, Object>>() {
                }).get("error");
        return error;
    }

    @Test
    void everyContractOperationReachesItsServiceUnchanged() throws Exception {   // AC-1
        for (RouteTable.Route route : RouteTable.load().routes()) {
            String path = route.path().replaceAll("\\{[^}]+}", "0193ab00-0000-7000-8000-000000000001");
            String method = route.methods().getFirst();
            String body = method.equals("GET") || method.equals("DELETE") ? null : "{\"route\":\"" + route.id() + "\"}";
            STUB.resetRequests();

            HttpResponse<String> reply = send(method, path, body);

            assertThat(reply.statusCode()).as(route.id()).isEqualTo(200);
            assertThat(reply.body()).as(route.id()).isEqualTo("from the stub");
            List<LoggedRequest> seen = StubCalls.requests(STUB);
            assertThat(seen).as(route.id()).singleElement().satisfies(r -> {
                assertThat(r.getMethod().getName()).isEqualTo(method);
                assertThat(r.getUrl()).isEqualTo(path);
                assertThat(r.getBodyAsString()).isEqualTo(body == null ? "" : body);
            });
        }
    }

    @Test
    void anUnknownPathIsNotFoundInTheErrorShape() throws Exception {   // AC-2
        HttpResponse<String> reply = send("GET", "/v1/nothing", null);

        assertThat(reply.statusCode()).isEqualTo(404);
        assertThat(reply.headers().firstValue("Content-Type")).hasValueSatisfying(
                type -> assertThat(type).startsWith("application/json"));
        assertThat(error(reply)).containsEntry("code", "NOT_FOUND").containsKey("message").containsKey("field");
        assertThat(StubCalls.events(STUB)).isEmpty();
    }

    @Test
    void aKnownPathWithAnotherMethodIsMethodNotAllowedWithAllow() throws Exception {   // AC-3
        HttpResponse<String> reply = send("GET", "/v1/auth/login", null);

        assertThat(reply.statusCode()).isEqualTo(405);
        assertThat(reply.headers().firstValue("Allow")).hasValue("POST");
        assertThat(error(reply)).containsEntry("code", "METHOD_NOT_ALLOWED");
        assertThat(StubCalls.events(STUB)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/v1/auth/..%2F..%2Fgraphql", "/v1/auth/%2e%2e/graphql", "/v1/uploads/a%2Fb"})
    void pathTricksAreNotFoundAndReachNoService(String path) throws Exception {   // AC-12
        HttpResponse<String> reply = send("POST", path, "{}");

        assertThat(reply.statusCode()).isEqualTo(404);
        assertThat(error(reply)).containsEntry("code", "NOT_FOUND");
        assertThat(StubCalls.events(STUB)).isEmpty();
    }

    @Test
    void repeatedSlashesAreFoldedBeforeRouting() throws Exception {
        HttpResponse<String> reply = send("POST", "//v1/auth//login", "{}");

        assertThat(reply.statusCode()).isEqualTo(200);
        assertThat(StubCalls.events(STUB)).singleElement()
                .satisfies(e -> assertThat(e.getRequest().getUrl()).isEqualTo("/v1/auth/login"));
    }
}
