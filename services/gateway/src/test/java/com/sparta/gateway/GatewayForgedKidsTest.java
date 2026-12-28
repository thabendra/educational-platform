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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.github.tomakehurst.wiremock.WireMockServer;

import io.micrometer.core.instrument.MeterRegistry;

/** GW-02 AC-6 on a gateway of its own (its unknown-kid fetch not used yet): forged kids can't flood Account. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayForgedKidsTest {

    static final FakeAccount ACCOUNT = new FakeAccount();
    static final WireMockServer SERVICES = new WireMockServer(wireMockConfig().dynamicPort());

    @DynamicPropertySource
    static void targets(DynamicPropertyRegistry registry) {
        ACCOUNT.start();
        ACCOUNT.publish(TestTokens.PUBLIC);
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

    @Autowired
    JwksKeys keys;

    @Autowired
    MeterRegistry meters;

    final HttpClient http = HttpClient.newHttpClient();

    @Test
    void aHundredRandomKidsInTenSecondsFetchAtMostOnceAndAreAllRefused() throws Exception {   // AC-6
        ACCOUNT.loadInto(keys);
        int before = ACCOUNT.keyFetches();
        long started = System.nanoTime();

        List<CompletableFuture<HttpResponse<String>>> replies = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            Map<String, Object> header = TokenCheckerTest.header();
            header.put("kid", UUID.randomUUID().toString());
            String token = TokenCheckerTest.sign(TestTokens.PAIR, header,
                    TokenCheckerTest.claims(Instant.now().getEpochSecond() + 60));
            replies.add(http.sendAsync(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/graphql"))
                    .POST(HttpRequest.BodyPublishers.ofString("{}")).header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + token).build(), HttpResponse.BodyHandlers.ofString()));
        }
        CompletableFuture.allOf(replies.toArray(CompletableFuture[]::new)).join();

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
        assertThat(replies).allSatisfy(reply -> assertThat(reply.join().statusCode()).isEqualTo(401));
        assertThat(ACCOUNT.keyFetches() - before).isLessThanOrEqualTo(1);
        assertThat(StubCalls.requests(SERVICES)).isEmpty();
        assertThat(meters.get(JwtFilter.REJECTED_METRIC).tag("reason", "kid").counter().count()).isEqualTo(100);
    }
}
