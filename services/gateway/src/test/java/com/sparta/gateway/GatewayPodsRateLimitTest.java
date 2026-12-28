package com.sparta.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.github.tomakehurst.wiremock.WireMockServer;

/**
 * GW-03 across three gateway pods sharing one Gateway Redis (Testcontainers): the counts are shared, so spreading
 * requests over pods gains nothing (AC-3, the threat "spreading requests over many gateway pods").
 */
@Testcontainers
class GatewayPodsRateLimitTest {

    @Container
    static GenericContainer<?> redisContainer = new GenericContainer<>("redis:7.4.12-alpine").withExposedPorts(6379);

    static final WireMockServer SERVICES = new WireMockServer(wireMockConfig().dynamicPort());
    static GatewayPods pods;

    @BeforeAll
    static void startPods() {
        SERVICES.start();
        SERVICES.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200)));
        pods = new GatewayPods(3, SERVICES, redisContainer.getHost(), redisContainer.getMappedPort(6379));
    }

    @AfterAll
    static void stopPods() {
        pods.close();
        SERVICES.stop();
    }

    @BeforeEach
    void minute() throws InterruptedException {
        GatewayRateLimitTest.awayFromTheMinutesEnd();
    }

    long reached(String path) {
        return StubCalls.requests(SERVICES).stream().filter(r -> r.getUrl().equals(path)).count();
    }

    @Test
    void thirtyLoginsAtTheSameMomentOnThreePodsLetExactly20Through() throws Exception {   // AC-3, NFR-SE-06
        String ip = GatewayRateLimitTest.newIp();
        long before = reached("/v1/auth/login");
        CountDownLatch go = new CountDownLatch(1);
        List<CompletableFuture<Integer>> replies = new ArrayList<>();
        try (ExecutorService threads = Executors.newFixedThreadPool(30)) {
            for (int i = 0; i < 30; i++) {
                int pod = i % pods.size();   // 10 to each pod
                replies.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        go.await();
                        return pods.http().send(pods.request(pod, "/v1/auth/login", ip, null),
                                HttpResponse.BodyHandlers.discarding()).statusCode();
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }, threads));
            }
            go.countDown();
            List<Integer> statuses = replies.stream().map(CompletableFuture::join).toList();

            assertThat(statuses.stream().filter(s -> s == 200)).hasSize(20);
            assertThat(statuses.stream().filter(s -> s == 429)).hasSize(10);
        }
        assertThat(reached("/v1/auth/login") - before).as("logins that reached Account").isEqualTo(20);
    }

    @Test
    void aUsersLimitIsOneLimitOverAllPods() throws Exception {   // AC-1 across pods
        UUID user = UUID.randomUUID();
        int allowed = 0;
        for (int i = 0; i < 150; i++) {
            allowed += pods.send(i % pods.size(), "/v1/graphql", GatewayRateLimitTest.newIp(), user) == 200 ? 1 : 0;
        }
        assertThat(allowed).isEqualTo(100);
    }

    @Test
    void aRefusalOnOnePodCountsNothingThatAnotherPodSees() throws Exception {   // AC-4 across pods
        String ip = GatewayRateLimitTest.newIp();
        for (int i = 0; i < 10; i++) {
            assertThat(pods.send(0, "/v1/signups", ip, null)).isEqualTo(200);
        }
        assertThat(pods.send(1, "/v1/signups", ip, null)).as("the 11th, on another pod").isEqualTo(429);

        // The general per-IP bucket (60) took the 10, not the refused one: 50 more fit on a third pod's route.
        int allowed = 0;
        for (int i = 0; i < 55; i++) {
            allowed += pods.send(2, "/v1/auth/refresh", ip, null) == 200 ? 1 : 0;
        }
        assertThat(allowed).isEqualTo(50);
    }

    @Test
    void withGatewayRedisDownEachPodLimitsOnItsOwnSoAtMostPodsTimesTheLimit() throws Exception {   // the accepted risk
        String ip = GatewayRateLimitTest.newIp();
        try (GatewayPods alone = new GatewayPods(3, SERVICES, "localhost", 1)) {   // no Redis: memory in each pod
            int allowed = 0;
            for (int i = 0; i < 90; i++) {
                allowed += alone.send(i % alone.size(), "/v1/auth/login", ip, null) == 200 ? 1 : 0;
            }
            assertThat(allowed).as("20 per pod, never unlimited").isEqualTo(3 * 20);
        }
    }
}
