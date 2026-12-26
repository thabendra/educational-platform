package com.sparta.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.github.tomakehurst.wiremock.WireMockServer;

/**
 * The way back (GW-01 AC-7, AC-8): reply headers on every reply, CORS for the web origin only, one access log line.
 * The allowed origin is the catalogue's default, https://app.sparta.example.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
class GatewayRepliesTest {

    static final WireMockServer STUB = new WireMockServer(wireMockConfig().dynamicPort());
    static final String WEB = "https://app.sparta.example";
    static final String EVIL = "https://evil.example";

    @DynamicPropertySource
    static void targets(DynamicPropertyRegistry registry) {
        STUB.start();
        for (String target : List.of("account", "video", "graphql", "chat", "notification")) {
            registry.add("sparta.gateway.targets." + target, () -> "http://localhost:" + STUB.port());
        }
    }

    @AfterAll
    static void stopStub() {
        STUB.stop();
    }

    @LocalServerPort
    int port;

    final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @BeforeEach
    void reset() {
        STUB.resetAll();
        // A careless service: its own cache, server and CORS headers must not reach the client.
        STUB.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("from the stub")
                .withHeader("Server", "jetty-in-the-service").withHeader("Cache-Control", "max-age=999")
                .withHeader("Access-Control-Allow-Origin", "*")));
    }

    HttpResponse<String> send(String method, String path, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        request.method(method, method.equals("POST") ? HttpRequest.BodyPublishers.ofString("{}")
                : HttpRequest.BodyPublishers.noBody());
        if (method.equals("POST")) {
            request.header("Content-Type", "application/json");
        }
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    static void assertSecurityHeaders(HttpHeaders headers) {
        assertThat(headers.firstValue("X-Request-Id")).isPresent();
        assertThat(headers.firstValue("Strict-Transport-Security")).hasValue("max-age=31536000; includeSubDomains");
        assertThat(headers.firstValue("X-Content-Type-Options")).hasValue("nosniff");
        assertThat(headers.firstValue("Referrer-Policy")).hasValue("no-referrer");
        assertThat(headers.firstValue("Content-Security-Policy")).hasValue("default-src 'none'; frame-ancestors 'none'");
        assertThat(headers.firstValue("Server")).isEmpty();
    }

    // ---------- reply headers (AC-8) ----------

    @Test
    void aServicesReplyGetsTheGatewaysHeaders() throws Exception {
        HttpResponse<String> reply = send("POST", "/v1/auth/login");

        assertThat(reply.statusCode()).isEqualTo(200);
        assertSecurityHeaders(reply.headers());
        assertThat(reply.headers().allValues("Cache-Control")).containsExactly("no-store");
        assertThat(reply.headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
    }

    @Test
    void theGatewaysOwnErrorsGetThemToo() throws Exception {
        HttpResponse<String> reply = send("GET", "/v1/nothing");

        assertThat(reply.statusCode()).isEqualTo(404);
        assertSecurityHeaders(reply.headers());
        assertThat(reply.headers().allValues("Cache-Control")).containsExactly("no-store");
    }

    @Test
    void theJwksMayBeCachedForFiveMinutesButNotItsErrors() throws Exception {
        assertThat(send("GET", "/.well-known/jwks.json").headers().allValues("Cache-Control"))
                .containsExactly("public, max-age=300");

        STUB.stubFor(get("/.well-known/jwks.json").willReturn(aResponse().withStatus(503)));
        assertThat(send("GET", "/.well-known/jwks.json").headers().allValues("Cache-Control"))
                .containsExactly("no-store");
    }

    // ---------- CORS (AC-7) ----------

    @Test
    void aPreflightFromAnotherOriginGetsNoCorsHeaders() throws Exception {   // AC-7
        HttpResponse<String> reply = send("OPTIONS", "/v1/auth/login", "Origin", EVIL,
                "Access-Control-Request-Method", "POST");

        assertThat(reply.statusCode()).isEqualTo(403);
        assertThat(reply.headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
        assertSecurityHeaders(reply.headers());
        assertThat(STUB.getAllServeEvents()).isEmpty();
    }

    @Test
    void aPreflightFromTheWebAppIsAllowed() throws Exception {   // AC-7
        HttpResponse<String> reply = send("OPTIONS", "/v1/auth/login", "Origin", WEB,
                "Access-Control-Request-Method", "POST", "Access-Control-Request-Headers", "content-type, idempotency-key");

        assertThat(reply.statusCode()).isEqualTo(204);
        HttpHeaders headers = reply.headers();
        assertThat(headers.firstValue("Access-Control-Allow-Origin")).hasValue(WEB);
        assertThat(headers.firstValue("Access-Control-Allow-Methods")).hasValue("GET,POST,DELETE");
        assertThat(headers.firstValue("Access-Control-Allow-Headers"))
                .hasValue("Authorization, Content-Type, Idempotency-Key, X-Request-Id, X-Upload-Token");
        assertThat(headers.firstValue("Access-Control-Max-Age")).hasValue("600");
        assertThat(headers.firstValue("Access-Control-Allow-Credentials")).isEmpty();
        assertThat(STUB.getAllServeEvents()).isEmpty();
    }

    @Test
    void aPreflightAskingForAnotherHeaderOrMethodIsRefused() throws Exception {
        assertThat(send("OPTIONS", "/v1/auth/login", "Origin", WEB, "Access-Control-Request-Method", "POST",
                "Access-Control-Request-Headers", "X-User-Id").statusCode()).isEqualTo(403);
        assertThat(send("OPTIONS", "/v1/auth/login", "Origin", WEB, "Access-Control-Request-Method", "PUT")
                .statusCode()).isEqualTo(403);
    }

    @Test
    void onlyStreamAccessAllowsCredentials() throws Exception {   // A-35
        HttpResponse<String> reply = send("OPTIONS", "/v1/videos/0193ab00-0000-7000-8000-000000000001/stream-access",
                "Origin", WEB, "Access-Control-Request-Method", "POST");

        assertThat(reply.statusCode()).isEqualTo(204);
        assertThat(reply.headers().firstValue("Access-Control-Allow-Credentials")).hasValue("true");
        assertThat(reply.headers().firstValue("Access-Control-Allow-Origin")).hasValue(WEB);
    }

    @Test
    void aRequestFromTheWebAppGetsTheOriginAndTheExposedHeaders() throws Exception {
        HttpResponse<String> reply = send("POST", "/v1/auth/login", "Origin", WEB);

        assertThat(reply.headers().allValues("Access-Control-Allow-Origin")).containsExactly(WEB);
        assertThat(reply.headers().firstValue("Access-Control-Expose-Headers"))
                .hasValue("X-Request-Id, RateLimit-Limit, RateLimit-Remaining, Retry-After");
        assertThat(reply.headers().firstValue("Access-Control-Allow-Credentials")).isEmpty();
    }

    @Test
    void aRequestFromAnotherOriginGoesOnWithoutCorsHeaders() throws Exception {
        HttpResponse<String> reply = send("POST", "/v1/auth/login", "Origin", EVIL);

        assertThat(reply.statusCode()).isEqualTo(200);
        assertThat(reply.headers().map().keySet()).noneMatch(h -> h.toLowerCase().startsWith("access-control-"));
    }

    @Test
    void anOptionsRequestThatIsNoPreflightIsStillMethodNotAllowed() throws Exception {
        assertThat(send("OPTIONS", "/v1/auth/login").statusCode()).isEqualTo(405);
    }

    // ---------- access log ----------

    @Test
    void eachRequestWritesOneAccessLineWithoutTheQueryOrTheIp(CapturedOutput output) throws Exception {
        String id = "0193ab00-0000-7000-8000-0000000000ac";

        send("POST", "/v1/auth/login?resetCode=123456", "X-Request-Id", id, "X-Forwarded-For", "9.9.9.9",
                "Authorization", "Bearer secret-token");

        List<String> lines = output.getOut().lines().filter(l -> l.contains("\"gateway.access\"") && l.contains(id))
                .toList();
        assertThat(lines).singleElement().satisfies(line -> {
            assertThat(line).contains("\"request_id\":\"" + id + "\"", "\"method\":\"POST\"",
                    "\"routeId\":\"account.login\"", "\"path\":\"/v1/auth/login\"", "\"status\":200",
                    "\"durationMs\":", "\"clientIpHash\":\"" + AccessLogFilter.hash("9.9.9.9") + "\"");
            assertThat(line).doesNotContain("resetCode", "123456", "9.9.9.9", "secret-token");
        });
    }

    @Test
    void theGatewaysOwnErrorsAreLoggedToo(CapturedOutput output) throws Exception {
        String id = "0193ab00-0000-7000-8000-0000000000ad";

        send("GET", "/v1/nothing", "X-Request-Id", id);

        assertThat(output.getOut().lines().filter(l -> l.contains("\"gateway.access\"") && l.contains(id)))
                .singleElement().satisfies(line -> assertThat(line).contains("\"status\":404"));
    }
}
