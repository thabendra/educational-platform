package com.sparta.gateway;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.http.client.ReactorResourceFactory;

import com.github.tomakehurst.wiremock.WireMockServer;

/**
 * Several whole gateways in one test JVM (GW-03 step 5), as several pods: each its own application context and
 * random ports and network threads, all with the same targets (one WireMock) and the same Gateway Redis. The
 * limiter keeps no state in the JVM but the in-memory fallback, which is per context, as per pod.
 */
final class GatewayPods implements AutoCloseable {

    private final List<ConfigurableApplicationContext> pods = new ArrayList<>();
    private final List<Integer> ports = new ArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();

    GatewayPods(int count, WireMockServer services, String redisHost, int redisPort) {
        for (int i = 0; i < count; i++) {
            List<String> args = new ArrayList<>(List.of("--server.port=0", "--management.server.port=0",
                    "--spring.data.redis.host=" + redisHost, "--spring.data.redis.port=" + redisPort,
                    // a busy test machine may answer slower than 50 ms; the timeout is RedisRateLimiterTest's
                    "--sparta.gateway.rate-limit.redis-timeout-ms=2000"));
            for (String target : List.of("account", "video", "graphql", "chat", "notification")) {
                args.add("--sparta.gateway.targets." + target + "=http://localhost:" + services.port());
            }
            ConfigurableApplicationContext pod = new SpringApplicationBuilder(GatewayApplication.class)
                    .initializers(GatewayPods::ownNetworkThreads).run(args.toArray(String[]::new));
            pods.add(pod);
            ports.add(pod.getEnvironment().getProperty("local.server.port", Integer.class));
            TestTokens.serveKeys(services, pod.getBean(JwksKeys.class));
        }
    }

    /**
     * Each pod its own Reactor Netty threads, as a real pod: by default all servers in a JVM share global ones, and
     * closing one context would stop them for the others.
     */
    private static void ownNetworkThreads(ConfigurableApplicationContext context) {
        ((GenericApplicationContext) context).registerBean(ReactorResourceFactory.class, () -> {
            ReactorResourceFactory own = new ReactorResourceFactory();
            own.setUseGlobalResources(false);
            return own;
        });
    }

    int size() {
        return pods.size();
    }

    /** A request to pod number i (0-based), from the client IP, with a token when the user is not null. */
    HttpRequest request(int pod, String path, String ip, UUID user) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + ports.get(pod) + path))
                .header("X-Forwarded-For", ip).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"));
        if (user != null) {
            b.header("Authorization",
                    "Bearer " + TestTokens.token(user, "VENDOR", Instant.now().getEpochSecond() + 300));
        }
        return b.build();
    }

    int send(int pod, String path, String ip, UUID user) throws Exception {
        return http.send(request(pod, path, ip, user), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    HttpClient http() {
        return http;
    }

    @Override
    public void close() {
        pods.forEach(ConfigurableApplicationContext::close);
    }
}
