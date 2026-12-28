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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.github.tomakehurst.wiremock.WireMockServer;

import io.micrometer.core.instrument.MeterRegistry;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * GW-03 on a whole gateway: real HTTP in, every filter, the real route table and Lua script in a Testcontainers
 * Gateway Redis, one WireMock for every service (the JWKS included). AC-1, AC-2, AC-4, AC-5, AC-7, AC-8, and what is
 * never counted. AC-3 (three gateways) and AC-6 (Redis stopped) come with the in-memory fallback.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
class GatewayRateLimitTest {

    @Container
    static GenericContainer<?> redisContainer = new GenericContainer<>("redis:7.4.12-alpine").withExposedPorts(6379);

    static final WireMockServer SERVICES = new WireMockServer(wireMockConfig().dynamicPort());

    @DynamicPropertySource
    static void wiring(DynamicPropertyRegistry registry) {
        SERVICES.start();
        for (String target : List.of("account", "video", "graphql", "chat", "notification")) {
            registry.add("sparta.gateway.targets." + target, () -> "http://localhost:" + SERVICES.port());
        }
        registry.add("spring.data.redis.host", redisContainer::getHost);
        registry.add("spring.data.redis.port", () -> redisContainer.getMappedPort(6379));
        // A busy test machine may answer slower than 50 ms; the timeout itself is RedisRateLimiterTest's.
        registry.add("sparta.gateway.rate-limit.redis-timeout-ms", () -> 2_000);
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

    @Autowired
    ReactiveStringRedisTemplate redis;

    final HttpClient http = HttpClient.newHttpClient();
    final JsonMapper json = JsonMapper.builder().build();

    @BeforeEach
    void reset() {
        SERVICES.resetAll();
        SERVICES.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("from the service")));
        TestTokens.serveKeys(SERVICES, keys);
    }

    /** A fresh client IP per test: buckets never meet. */
    static String newIp() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        return "10." + r.nextInt(256) + "." + r.nextInt(256) + "." + (1 + r.nextInt(254));
    }

    /** Exact counts must stay inside one minute of the sliding window: wait out a minute's last 10 s. */
    static void awayFromTheMinutesEnd() throws InterruptedException {
        long left = SlidingWindow.WINDOW_MS - Math.floorMod(System.currentTimeMillis(), SlidingWindow.WINDOW_MS);
        if (left < 10_000) {
            Thread.sleep(left + 100);
        }
    }

    HttpResponse<String> send(String method, String path, String ip, String bearer) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("X-Forwarded-For", ip).header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString("{}"));
        if (bearer != null) {
            b.header("Authorization", bearer);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    static String bearer(UUID user) {
        return "Bearer " + TestTokens.token(user, "VENDOR", java.time.Instant.now().getEpochSecond() + 300);
    }

    List<Integer> statuses(int times, String method, String path, String ip, String bearer) throws Exception {
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < times; i++) {
            statuses.add(send(method, path, ip, bearer).statusCode());
        }
        return statuses;
    }

    long reached(String path) {
        return StubCalls.requests(SERVICES).stream().filter(r -> r.getUrl().equals(path)).count();
    }

    @Test
    void aUserGets100GraphqlRequestsAMinuteThen429WithRetryAfter() throws Exception {   // AC-1
        awayFromTheMinutesEnd();
        String user = bearer(UUID.randomUUID());

        List<Integer> statuses = statuses(150, "POST", "/v1/graphql", newIp(), user);

        assertThat(statuses.stream().filter(s -> s == 200)).hasSize(100);
        assertThat(statuses.subList(100, 150)).containsOnly(429);
        HttpResponse<String> refused = send("POST", "/v1/graphql", newIp(), user);   // another IP: still the user
        assertThat(refused.statusCode()).isEqualTo(429);
        long retryAfter = Long.parseLong(refused.headers().firstValue("Retry-After").orElseThrow());
        assertThat(retryAfter).isBetween(1L, 120L);
        JsonNode error = json.readTree(refused.body()).get("error");
        assertThat(error.get("code").asString()).isEqualTo("RATE_LIMITED");
        assertThat(error.get("message").asString()).isEqualTo("Too many requests. Try again in a moment.");
        assertThat(error.get("details").get("retryAfterSec").asLong()).isEqualTo(retryAfter);
        assertThat(error.get("requestId").asString()).isNotBlank();
        assertThat(reached("/v1/graphql")).isEqualTo(100);
    }

    @Test
    void aWarmedUpGatewayCountsInRedisFromTheStart() throws Exception {   // the warm-up: no fallback at start
        String ip = newIp();

        send("POST", "/v1/auth/login", ip, null);

        assertThat(meters.get(ResilientRateLimiter.FALLBACK_GAUGE).gauge().value()).isZero();
        String general = RedisRateLimiter.key(new RateLimits.Bucket("ip:" + ip, 60),
                SlidingWindow.minute(System.currentTimeMillis()));
        assertThat(redis.hasKey(general).block()).isTrue();
    }

    @Test
    void oneIpGets10SignupStartsAMinute() throws Exception {   // AC-2
        awayFromTheMinutesEnd();

        List<Integer> statuses = statuses(15, "POST", "/v1/signups", newIp(), null);

        assertThat(statuses.subList(0, 10)).containsOnly(200);
        assertThat(statuses.subList(10, 15)).containsOnly(429);
        assertThat(reached("/v1/signups")).isEqualTo(10);
        assertThat(meters.get(RateLimitFilter.METRIC).tag("routeId", "account.startSignup").tag("bucket", "op")
                .counter().count()).isGreaterThanOrEqualTo(5);
    }

    @Test
    void aRequestARouteBucketRefusesDoesNotCountInTheGeneralOne() throws Exception {   // AC-4
        awayFromTheMinutesEnd();
        String ip = newIp();
        statuses(15, "POST", "/v1/signups", ip, null);   // 10 counted, 5 refused by the sign-up bucket

        String general = RedisRateLimiter.key(new RateLimits.Bucket("ip:" + ip, 60),
                SlidingWindow.minute(System.currentTimeMillis()));
        assertThat(redis.opsForValue().get(general).block()).isEqualTo("10");
    }

    @Test
    void aLimitedRouteSaysItsLimitAndWhatIsLeft() throws Exception {   // AC-5
        awayFromTheMinutesEnd();

        HttpResponse<String> first = send("POST", "/v1/auth/login", newIp(), null);

        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(first.headers().firstValue("RateLimit-Limit")).hasValue("20");   // login's 20 per IP: the tightest
        assertThat(first.headers().firstValue("RateLimit-Remaining")).hasValue("19");
    }

    @Test
    void partUrlsAreCountedPerUpload() throws Exception {   // AC-7
        awayFromTheMinutesEnd();
        String ip = newIp();
        String upload = UUID.randomUUID().toString();

        List<Integer> statuses = statuses(61, "POST", "/v1/uploads/" + upload + "/part-urls", ip, null);

        assertThat(statuses.subList(0, 60)).containsOnly(200);
        assertThat(statuses.get(60)).isEqualTo(429);
        assertThat(send("POST", "/v1/uploads/" + UUID.randomUUID() + "/part-urls", ip, null).statusCode())
                .as("another upload of the same vendor").isEqualTo(200);
    }

    @Test
    void streamAccessIsCountedPerUserAndVideo() throws Exception {   // AC-8
        awayFromTheMinutesEnd();
        String user = bearer(UUID.randomUUID());
        String ip = newIp();

        List<Integer> statuses = statuses(11, "POST", "/v1/videos/video-a/stream-access", ip, user);

        assertThat(statuses.subList(0, 10)).containsOnly(200);
        assertThat(statuses.get(10)).isEqualTo(429);
        assertThat(send("POST", "/v1/videos/video-b/stream-access", ip, user).statusCode()).isEqualTo(200);
    }

    @Test
    void theJwksAndPreflightsAreNeverCountedAndCarryNoLimitHeaders() throws Exception {
        String ip = newIp();
        for (int i = 0; i < 70; i++) {   // more than the 60 per IP of public routes
            HttpResponse<String> jwks = send("GET", "/.well-known/jwks.json", ip, null);
            assertThat(jwks.statusCode()).isEqualTo(200);
            assertThat(jwks.headers().firstValue("RateLimit-Limit")).isEmpty();
        }
        HttpRequest preflight = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/signups"))
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).header("X-Forwarded-For", ip)
                .header("Origin", "https://nowhere.example").header("Access-Control-Request-Method", "POST").build();
        assertThat(http.send(preflight, HttpResponse.BodyHandlers.ofString()).headers().firstValue("RateLimit-Limit"))
                .isEmpty();
        assertThat(send("POST", "/v1/signups", ip, null).headers().firstValue("RateLimit-Remaining")).hasValue("9");
    }

    @Test
    void aRefusalIsLoggedOncePerBucketAMinuteWithoutTheIp(CapturedOutput output) throws Exception {
        awayFromTheMinutesEnd();
        String ip = newIp();

        statuses(14, "POST", "/v1/invites/inspect", ip, null);   // 10 allowed, 4 refused

        List<String> lines = output.getAll().lines()
                .filter(l -> l.contains("\"gateway.rate_limited\"") && l.contains("account.inspectInvite")).toList();
        assertThat(lines).hasSize(1);
        assertThat(lines.get(0)).contains("\"clientIpHash\":\"" + AccessLogFilter.hash(ip) + "\"")
                .contains("\"bucket\":\"op\"").doesNotContain(ip);
    }
}
