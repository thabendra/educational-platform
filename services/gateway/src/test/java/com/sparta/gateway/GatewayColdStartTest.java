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

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.github.tomakehurst.wiremock.WireMockServer;

/**
 * GW-02 AC-8: a gateway started while Account's JWKS can't be had. Account's own routes answer here, so the public
 * route shows what the gateway does (it lets it through): with Account wholly down it would be GW-01's 503 from the
 * target instead.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayColdStartTest {

    static final FakeAccount ACCOUNT = new FakeAccount();
    static final WireMockServer SERVICES = new WireMockServer(wireMockConfig().dynamicPort());

    @DynamicPropertySource
    static void targets(DynamicPropertyRegistry registry) {
        ACCOUNT.start();
        ACCOUNT.failKeys();
        SERVICES.start();
        SERVICES.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("from the service")));
        FakeAccount.targets(ACCOUNT, SERVICES).forEach((name, url) -> registry.add("sparta.gateway.targets." + name, () -> url));
    }

    @AfterAll
    static void stopStubs() {
        SERVICES.stop();
        ACCOUNT.stop();
    }

    @LocalServerPort
    int port;

    @LocalManagementPort
    int managementPort;

    @Autowired
    JwksKeys keys;

    final HttpClient http = HttpClient.newHttpClient();

    @Test
    void bearerRoutesAre503PublicOnesWorkReadinessIsUpAndTheKeysComeWhenAccountDoes() throws Exception {   // AC-8
        GatewayKeyRotationTest.await(() -> ACCOUNT.keyFetches() >= 1);   // it tried, at start
        assertThat(keys.hasKeys()).isFalse();

        HttpResponse<String> bearer = send("POST", port, "/v1/graphql", TestTokens.bearer());
        HttpResponse<String> login = send("POST", port, "/v1/auth/login", null);
        HttpResponse<String> ready = send("GET", managementPort, "/actuator/health/readiness", null);

        assertThat(bearer.statusCode()).isEqualTo(503);
        assertThat(bearer.body()).contains("\"code\":\"SERVICE_UNAVAILABLE\"");
        assertThat(StubCalls.requests(SERVICES)).isEmpty();
        assertThat(login.statusCode()).isEqualTo(200);
        assertThat(login.body()).isEqualTo("from account");
        assertThat(ready.statusCode()).isEqualTo(200);
        assertThat(ready.body()).contains("\"status\":\"UP\"");

        ACCOUNT.publish(TestTokens.PUBLIC);   // Account is back: the 5 s retry gets the keys
        GatewayKeyRotationTest.await(() -> send("POST", port, "/v1/graphql", TestTokens.bearer()).statusCode() == 200);
    }

    private HttpResponse<String> send(String method, int to, String path, String authorization) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + to + path));
        request = method.equals("POST")
                ? request.POST(HttpRequest.BodyPublishers.ofString("{}")).header("Content-Type", "application/json")
                : request.GET();
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
