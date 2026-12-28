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
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.github.tomakehurst.wiremock.WireMockServer;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * GW-03 AC-6 on a whole gateway: Gateway Redis is not there at all (port 1), so this pod's memory decides with the
 * same numbers: one user's 150 GraphQL requests are 100 allowed and 50 refused, and gateway_rate_limit_fallback is 1.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayRateLimitFallbackTest {

    static final WireMockServer SERVICES = new WireMockServer(wireMockConfig().dynamicPort());

    @DynamicPropertySource
    static void wiring(DynamicPropertyRegistry registry) {
        SERVICES.start();
        SERVICES.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200)));
        for (String target : List.of("account", "video", "graphql", "chat", "notification")) {
            registry.add("sparta.gateway.targets." + target, () -> "http://localhost:" + SERVICES.port());
        }
        registry.add("spring.data.redis.port", () -> 1);   // Gateway Redis stopped
    }

    @AfterAll
    static void stopStub() {
        SERVICES.stop();
    }

    @LocalServerPort
    int port;

    @Autowired
    JwksKeys keys;

    @Autowired
    MeterRegistry meters;

    @Test
    void withGatewayRedisStoppedAUserStillGets100AMinute() throws Exception {   // AC-6
        TestTokens.serveKeys(SERVICES, keys);
        GatewayRateLimitTest.awayFromTheMinutesEnd();
        long exp = Instant.now().getEpochSecond() + 300;
        String bearer = "Bearer " + TestTokens.token(UUID.randomUUID(), "VENDOR", exp);
        HttpClient http = HttpClient.newHttpClient();
        int allowed = 0;
        int refused = 0;
        Map<Integer, Integer> statuses = new TreeMap<>();
        for (int i = 0; i < 150; i++) {
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/graphql"))
                    .header("Authorization", bearer).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
            int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            statuses.merge(status, 1, Integer::sum);
            allowed += status == 200 ? 1 : 0;
            refused += status == 429 ? 1 : 0;
        }

        assertThat(allowed).as("statuses %s", statuses).isEqualTo(100);
        assertThat(refused).isEqualTo(50);
        assertThat(meters.get(ResilientRateLimiter.FALLBACK_GAUGE).gauge().value()).isEqualTo(1);
    }
}
