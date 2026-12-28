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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.MACSigner;

/**
 * GW-02 AC-1 to AC-4, AC-9 and AC-10 on a whole gateway: real HTTP in, every filter, a WireMock Account (the JWKS)
 * and a WireMock for the services. AC-5 to AC-8 need a gateway of their own each: GatewayKeyRotationTest,
 * GatewayForgedKidsTest, GatewayColdStartTest.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
class GatewayJwtTest {

    static final FakeAccount ACCOUNT = new FakeAccount();
    static final WireMockServer SERVICES = new WireMockServer(wireMockConfig().dynamicPort());
    static final String ID = "0193ab00-0000-7000-8000-000000000001";

    @DynamicPropertySource
    static void targets(DynamicPropertyRegistry registry) {
        ACCOUNT.start();
        ACCOUNT.publish(TestTokens.PUBLIC);
        SERVICES.start();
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

    final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void reset() {
        SERVICES.resetAll();
        SERVICES.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("from the service")));
        ACCOUNT.publish(TestTokens.PUBLIC);
        ACCOUNT.loadInto(keys);
    }

    @Test
    void aValidTokenReachesGraphqlWithItsIdentity() throws Exception {   // AC-1
        UUID user = UUID.randomUUID();
        long exp = Instant.now().getEpochSecond() + 60;

        HttpResponse<String> reply = post("/v1/graphql", "Bearer " + TestTokens.token(user, "VENDOR", exp), Map.of());

        assertThat(reply.statusCode()).isEqualTo(200);
        assertThat(reply.body()).isEqualTo("from the service");
        assertThat(StubCalls.requests(SERVICES)).singleElement().satisfies(r -> {
            assertThat(r.getHeader("X-User-Id")).isEqualTo(user.toString());
            assertThat(r.getHeader("X-Role")).isEqualTo("VENDOR");
            assertThat(r.getHeader("X-Token-Exp")).isEqualTo(Long.toString(exp));
        });
    }

    @Test
    void aClientCantSendItsOwnIdentity() throws Exception {   // with or without a token, only the token's counts
        HttpResponse<String> withToken = post("/v1/graphql", TestTokens.bearer(),
                Map.of("X-User-Id", ID, "X-Role", "SUPER_ADMIN", "X-Token-Exp", "9999999999"));
        HttpResponse<String> publicRoute = post("/v1/auth/login", null, Map.of("X-User-Id", ID, "X-Role", "SUPER_ADMIN"));

        assertThat(withToken.statusCode()).isEqualTo(200);
        assertThat(publicRoute.statusCode()).isEqualTo(200);
        LoggedRequest graphql = StubCalls.requests(SERVICES).getFirst();
        assertThat(graphql.getHeader("X-User-Id")).isEqualTo(TestTokens.USER.toString());
        assertThat(graphql.getHeader("X-Role")).isEqualTo("CUSTOMER");
    }

    @Test
    void noAuthorizationIsRefusedAndTheServiceIsNotCalled() throws Exception {   // AC-2
        for (String path : List.of("/v1/graphql", "/v1/auth/logout", "/v1/videos/" + ID + "/delete")) {
            HttpResponse<String> reply = post(path, null, Map.of());

            assertThat(reply.statusCode()).as(path).isEqualTo(401);
            assertThat(reply.headers().firstValue("WWW-Authenticate")).as(path).hasValue("Bearer");
            assertThat(reply.body()).contains("\"code\":\"UNAUTHENTICATED\"").contains("Please log in again.");
        }
        assertThat(StubCalls.requests(SERVICES)).isEmpty();
    }

    @Test
    void aTokenExpiredTenSecondsAgoIsInvalidToken() throws Exception {   // AC-3
        String expired = "Bearer " + TestTokens.token(TestTokens.USER, "CUSTOMER", Instant.now().getEpochSecond() - 10);

        HttpResponse<String> reply = post("/v1/graphql", expired, Map.of());

        assertThat(reply.statusCode()).isEqualTo(401);
        assertThat(reply.headers().firstValue("WWW-Authenticate")).hasValue("Bearer error=\"invalid_token\"");
        assertThat(StubCalls.requests(SERVICES)).isEmpty();
    }

    @Test
    void everyBadTokenGetsTheSameReply() throws Exception {   // AC-4
        List<HttpResponse<String>> replies = new ArrayList<>();
        for (String token : badTokens().values()) {
            replies.add(post("/v1/graphql", "Bearer " + token, Map.of()));
        }

        assertThat(replies).allSatisfy(reply -> {
            assertThat(reply.statusCode()).isEqualTo(401);
            assertThat(reply.headers().firstValue("WWW-Authenticate")).hasValue("Bearer error=\"invalid_token\"");
        });
        assertThat(replies.stream().map(r -> r.body().replaceAll("\"requestId\":\"[^\"]*\"", "")).distinct()).hasSize(1);
        assertThat(StubCalls.requests(SERVICES)).isEmpty();
    }

    @Test
    void anUploadRouteReachesVideoWithItsCredentialUnchanged() throws Exception {   // AC-9
        HttpResponse<String> reply = post("/v1/uploads/" + ID + "/complete", null, Map.of("X-Upload-Token", "u-123"));

        assertThat(reply.statusCode()).isEqualTo(200);
        assertThat(StubCalls.requests(SERVICES)).singleElement().satisfies(r -> {
            assertThat(r.getUrl()).isEqualTo("/v1/uploads/" + ID + "/complete");
            assertThat(r.getHeader("X-Upload-Token")).isEqualTo("u-123");
            assertThat(r.containsHeader("Authorization")).isFalse();
            assertThat(r.containsHeader("X-User-Id")).isFalse();
        });
    }

    @Test
    void noTokenEverAppearsInTheLogs(CapturedOutput output) throws Exception {   // AC-10
        Map<String, String> bad = badTokens();
        String expired = TestTokens.token(TestTokens.USER, "CUSTOMER", Instant.now().getEpochSecond() - 10);
        bad.put("expired", expired);
        for (String token : bad.values()) {
            post("/v1/graphql", "Bearer " + token, Map.of());
            post("/v1/graphql?access_token=" + token, null, Map.of());   // never read, and never logged (NFR-SE-18)
        }
        post("/v1/graphql", "Basic dXNlcjpwYXNz", Map.of());

        String logs = output.getAll();
        assertThat(logs).contains("gateway.access");   // the access log did run
        for (Map.Entry<String, String> token : bad.entrySet()) {
            String[] parts = token.getValue().split("\\.", -1);
            assertThat(logs).as(token.getKey()).doesNotContain(token.getValue());
            for (String part : parts) {
                if (part.length() > 16) {
                    assertThat(logs).as(token.getKey() + " part").doesNotContain(part);
                }
            }
        }
        assertThat(logs).doesNotContain("dXNlcjpwYXNz").doesNotContain("access_token");
    }

    /** AC-4's tokens: alg none, HS256 with the public key as secret, an extra claim, exp 2 h ahead, 2 KB. */
    private static Map<String, String> badTokens() throws JOSEException {
        long soon = Instant.now().getEpochSecond() + 60;
        Map<String, String> tokens = new LinkedHashMap<>();
        Map<String, Object> none = new LinkedHashMap<>(Map.of("alg", "none", "kid", TestTokens.KID));
        tokens.put("alg none", TokenCheckerTest.b64(none) + "." + TokenCheckerTest.b64(claims(soon)) + ".");

        JWSObject hs = new JWSObject(new JWSHeader.Builder(JWSAlgorithm.HS256).keyID(TestTokens.KID).build(),
                new Payload(claims(soon)));
        hs.sign(new MACSigner(TestTokens.PAIR.getPublic().getEncoded()));
        tokens.put("HS256", hs.serialize());

        Map<String, Object> email = claims(soon);
        email.put("email", "a@b.example");
        tokens.put("extra claim", sign(email, header()));

        tokens.put("exp 2 h", sign(claims(Instant.now().getEpochSecond() + 7200), header()));

        Map<String, Object> big = header();
        big.put("x", "y".repeat(1500));
        tokens.put("2 KB", sign(claims(soon), big));
        return tokens;
    }

    private static Map<String, Object> claims(long exp) {
        Map<String, Object> claims = TokenCheckerTest.claims(exp);
        claims.put("sub", TestTokens.USER.toString());
        return claims;
    }

    private static Map<String, Object> header() {
        Map<String, Object> header = TokenCheckerTest.header();
        header.put("kid", TestTokens.KID);
        return header;
    }

    private static String sign(Map<String, Object> claims, Map<String, Object> header) {
        return TokenCheckerTest.sign(TestTokens.PAIR, header, claims);
    }

    private HttpResponse<String> post(String path, String authorization, Map<String, String> headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .POST(HttpRequest.BodyPublishers.ofString("{}")).header("Content-Type", "application/json");
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        headers.forEach(request::header);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
