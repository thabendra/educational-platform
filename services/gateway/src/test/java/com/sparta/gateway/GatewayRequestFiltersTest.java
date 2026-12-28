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
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;

import reactor.adapter.JdkFlowAdapter;
import reactor.core.publisher.Flux;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * The request filters in front of a stub service (A-30): request id, client IP, identity headers (AC-6) and the
 * body checks (AC-4, 415). What the stub records is what a service would see.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayRequestFiltersTest {

    static final WireMockServer STUB = new WireMockServer(wireMockConfig().dynamicPort());
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String ID = "0193ab00-0000-7000-8000-000000000001";
    static final int MB = 1048576;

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
        STUB.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("from the stub")));
        TestTokens.serveKeys(STUB, keys);
    }

    HttpRequest.Builder request(String method, String path, HttpRequest.BodyPublisher body) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).method(method, body)
                .header("Authorization", TestTokens.bearer());   // GW-02: what reaches a bearer route
    }

    @org.springframework.beans.factory.annotation.Autowired
    JwksKeys keys;


    HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> postJson(String path, String body, String... headers) throws Exception {
        HttpRequest.Builder request = request("POST", path, HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json");
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        return send(request);
    }

    LoggedRequest onlyRequestTheServiceSaw() {
        List<LoggedRequest> seen = StubCalls.requests(STUB);
        assertThat(seen).hasSize(1);
        return seen.getFirst();
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> error(HttpResponse<String> reply) {
        return (Map<String, Object>) JSON.readValue(reply.body(), new TypeReference<Map<String, Object>>() {
        }).get("error");
    }

    // ---------- request id (NFR-MA-01) ----------

    @Test
    void aValidRequestIdGoesToTheServiceAndBack() throws Exception {
        HttpResponse<String> reply = postJson("/v1/auth/login", "{}", "X-Request-Id", ID);

        assertThat(reply.headers().allValues("X-Request-Id")).containsExactly(ID);
        assertThat(onlyRequestTheServiceSaw().getHeader("X-Request-Id")).isEqualTo(ID);
    }

    @Test
    void aBadRequestIdIsReplacedByAUuidV7() throws Exception {
        HttpResponse<String> reply = postJson("/v1/auth/login", "{}", "X-Request-Id", "junk");

        String id = reply.headers().firstValue("X-Request-Id").orElseThrow();
        assertThat(UUID.fromString(id).version()).isEqualTo(7);
        assertThat(onlyRequestTheServiceSaw().getHeader("X-Request-Id")).isEqualTo(id);
    }

    @Test
    void theGatewaysOwnErrorsCarryTheRequestId() throws Exception {   // AC-2
        HttpResponse<String> reply = send(request("GET", "/v1/nothing", HttpRequest.BodyPublishers.noBody())
                .header("X-Request-Id", ID));

        assertThat(reply.statusCode()).isEqualTo(404);
        assertThat(reply.headers().firstValue("X-Request-Id")).hasValue(ID);
        assertThat(error(reply)).containsEntry("requestId", ID);
    }

    // ---------- client IP and identity headers ----------

    @Test
    void theServiceGetsOnlyTheClientAddressTheProxyAppended() throws Exception {
        postJson("/v1/auth/login", "{}", "X-Forwarded-For", "1.1.1.1, 9.9.9.9");

        LoggedRequest seen = onlyRequestTheServiceSaw();
        assertThat(seen.getHeaders().getHeader("X-Forwarded-For").values()).containsExactly("9.9.9.9");
        assertThat(seen.containsHeader("Forwarded")).isFalse();
    }

    @Test
    void withoutForwardedForTheClientIsTheConnection() throws Exception {
        postJson("/v1/auth/login", "{}");

        assertThat(onlyRequestTheServiceSaw().getHeaders().getHeader("X-Forwarded-For").values())
                .singleElement().satisfies(ip -> assertThat(ip).isIn("127.0.0.1", "0:0:0:0:0:0:0:1"));
    }

    @Test
    void identityHeadersFromAClientNeverReachTheService() throws Exception {   // AC-6, a public route
        postJson("/v1/auth/login", "{}", "X-User-Id", "0193ab00-0000-7000-8000-00000000dead", "X-Role", "ADMIN",
                "X-Token-Exp", "9999999999", "X-Sparta-Web-Key", "guess");

        LoggedRequest seen = onlyRequestTheServiceSaw();
        assertThat(seen.containsHeader("X-User-Id")).isFalse();
        assertThat(seen.containsHeader("X-Role")).isFalse();
        assertThat(seen.containsHeader("X-Token-Exp")).isFalse();
        assertThat(seen.containsHeader("X-Sparta-Web-Key")).isFalse();
    }

    // ---------- body checks (AC-4, 415) ----------

    @Test
    void aTwoMegabyteBodyIsTooLargeAndGraphqlNeverSeesIt() throws Exception {   // AC-4
        HttpResponse<String> reply = postJson("/v1/graphql", "{\"q\":\"" + "x".repeat(2 * MB) + "\"}");

        assertThat(reply.statusCode()).isEqualTo(413);
        assertThat(error(reply)).containsEntry("code", "PAYLOAD_TOO_LARGE");
        assertThat(StubCalls.events(STUB)).isEmpty();
    }

    @Test
    void aStreamedBodyWithoutLengthIsStoppedPastTheLimit() throws Exception {
        byte[] chunk = new byte[64 * 1024];
        Arrays.fill(chunk, (byte) 'x');
        Flux<ByteBuffer> twoMegabytes = Flux.range(0, 32).map(i -> ByteBuffer.wrap(chunk));
        HttpRequest.Builder request = request("POST", "/v1/graphql",
                HttpRequest.BodyPublishers.fromPublisher(JdkFlowAdapter.publisherToFlowPublisher(twoMegabytes)))
                .header("Content-Type", "application/json");

        HttpResponse<String> reply = send(request);

        assertThat(reply.statusCode()).isEqualTo(413);
        assertThat(error(reply)).containsEntry("code", "PAYLOAD_TOO_LARGE");
    }

    @Test
    void aBodyOfExactlyTheLimitPasses() throws Exception {
        String body = "\"" + "x".repeat(MB - 2) + "\"";

        HttpResponse<String> reply = postJson("/v1/graphql", body);

        assertThat(reply.statusCode()).isEqualTo(200);
        assertThat(onlyRequestTheServiceSaw().getBody()).hasSize(MB);
    }

    @Test
    void aBodyThatIsNotJsonIsUnsupported() throws Exception {
        HttpResponse<String> reply = send(request("POST", "/v1/auth/login", HttpRequest.BodyPublishers.ofString("a=b"))
                .header("Content-Type", "application/x-www-form-urlencoded"));

        assertThat(reply.statusCode()).isEqualTo(415);
        assertThat(error(reply)).containsEntry("code", "UNSUPPORTED_MEDIA_TYPE");
        assertThat(StubCalls.events(STUB)).isEmpty();
    }

    @Test
    void aRequestWithoutABodyNeedsNoContentType() throws Exception {
        HttpResponse<String> reply = send(request("POST", "/v1/auth/logout", HttpRequest.BodyPublishers.noBody()));

        assertThat(reply.statusCode()).isEqualTo(200);
    }
}
