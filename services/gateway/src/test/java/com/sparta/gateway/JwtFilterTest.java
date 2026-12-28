package com.sparta.gateway;

import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;

import com.github.tomakehurst.wiremock.WireMockServer;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/**
 * The filter's part of GW-02: which routes it checks, its replies (401, 503), the metric, and the identity it hands
 * on. The rules themselves are TokenCheckerTest's, the keys JwksKeysTest's. A mock exchange has no application
 * context, so the filter is given none as the API's either.
 */
class JwtFilterTest {

    static final WireMockServer ACCOUNT = new WireMockServer(wireMockConfig().dynamicPort());
    static final RouteTable ROUTES = RouteTable.load();

    SimpleMeterRegistry meters;
    JwksKeys keys;
    JwtFilter filter;
    final AtomicReference<ServerWebExchange> passed = new AtomicReference<>();
    final WebFilterChain chain = exchange -> {
        passed.set(exchange);
        return Mono.empty();
    };

    @BeforeAll
    static void startAccount() {
        ACCOUNT.start();
    }

    @AfterAll
    static void stopAccount() {
        ACCOUNT.stop();
    }

    @BeforeEach
    void loadedKeys() {
        ACCOUNT.resetAll();
        meters = new SimpleMeterRegistry();
        keys = keysAt("http://localhost:" + ACCOUNT.port() + JwksKeys.PATH);
        TestTokens.serveKeys(ACCOUNT, keys);
        filter = filter(keys);
    }

    @Test
    void aValidTokenGoesOnWithItsIdentity() {   // AC-1's half here: the headers are ToService's (below)
        long exp = Instant.now().getEpochSecond() + 60;
        MockServerWebExchange exchange = post("/v1/graphql",
                "Bearer " + TestTokens.token(TestTokens.USER, "VENDOR", exp));

        filter.filter(exchange, chain).block();

        assertThat(passed.get()).isNotNull();
        assertThat(JwtFilter.identity(passed.get()))
                .hasValue(new TokenChecker.Accepted(TestTokens.USER, "VENDOR", exp));
        assertThat(exchange.getResponse().getStatusCode()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/v1/graphql", "/v1/auth/logout", "/v1/auth/logout-all", "/v1/uploads",
            "/v1/videos/0193ab00-0000-7000-8000-000000000001/delete",
            "/v1/videos/0193ab00-0000-7000-8000-000000000001/delete-again",
            "/v1/videos/0193ab00-0000-7000-8000-000000000001/stream-access"})
    void everyBearerRouteNeedsAToken(String path) {   // AC-2
        MockServerWebExchange exchange = post(path, null);

        filter.filter(exchange, chain).block();

        assertThat(passed.get()).as("the service was called").isNull();
        assertThat(exchange.getResponse().getStatusCode().value()).isEqualTo(401);
        assertThat(exchange.getResponse().getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
        assertThat(body(exchange)).contains("\"code\":\"UNAUTHENTICATED\"").contains("Please log in again.")
                .doesNotContain("missing");
        assertThat(rejected("missing")).isEqualTo(1);
    }

    @Test
    void theNotificationStreamNeedsAToken() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/v1/notifications/stream"));

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void aBadTokenIsInvalidTokenAndTheReplyNeverSaysWhy() {   // AC-3, AC-4: one reply for every reason
        String expired = "Bearer " + TestTokens.token(TestTokens.USER, "CUSTOMER", Instant.now().getEpochSecond() - 10);
        String forgedKid = "Bearer " + TokenCheckerTest.sign(TestTokens.PAIR, withKid("forged"),
                TokenCheckerTest.claims(Instant.now().getEpochSecond() + 60));
        String otherKey = "Bearer " + TokenCheckerTest.sign(TokenCheckerTest.pair(), withKid(TestTokens.KID),
                TokenCheckerTest.claims(Instant.now().getEpochSecond() + 60));

        String reply = null;
        for (String bad : new String[] {expired, forgedKid, otherKey}) {
            passed.set(null);
            MockServerWebExchange exchange = post("/v1/graphql", bad);
            filter.filter(exchange, chain).block();

            assertThat(passed.get()).isNull();
            assertThat(exchange.getResponse().getStatusCode().value()).isEqualTo(401);
            assertThat(exchange.getResponse().getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE))
                    .isEqualTo("Bearer error=\"invalid_token\"");
            String body = body(exchange).replaceAll("\"requestId\":\"[^\"]*\"", "");
            assertThat(reply == null || reply.equals(body)).as("the same reply").isTrue();
            reply = body;
        }
        assertThat(rejected("expired")).isEqualTo(1);
        assertThat(rejected("kid")).isEqualTo(1);
        assertThat(rejected("signature")).isEqualTo(1);
    }

    @Test
    void aMalformedHeaderIsPlainBearer() {
        MockServerWebExchange exchange = post("/v1/graphql", "Basic dXNlcjpwYXNz");

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
        assertThat(rejected("malformed")).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/v1/auth/login", "/v1/auth/refresh", "/v1/signups", "/.well-known/jwks.json"})
    void publicRoutesPassUntouchedWithOrWithoutAToken(String path) {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                (path.startsWith("/.well-known") ? MockServerHttpRequest.get(path) : MockServerHttpRequest.post(path))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer not-even-a-token"));

        filter.filter(exchange, chain).block();

        assertThat(passed.get()).isSameAs(exchange);
        assertThat(JwtFilter.identity(passed.get())).isEmpty();
    }

    @Test
    void uploadCredentialRoutesPassWithoutAToken() {   // AC-9's half here: Video checks X-Upload-Token
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest
                .post("/v1/uploads/0193ab00-0000-7000-8000-000000000001/complete").header("X-Upload-Token", "u"));

        filter.filter(exchange, chain).block();

        assertThat(passed.get()).isSameAs(exchange);
    }

    @Test
    void withNoKeysAtAllBearerRoutesAre503AndPublicOnesWork() {   // AC-8's half here
        JwtFilter cold = filter(keysAt("http://localhost:1" + JwksKeys.PATH));
        MockServerWebExchange bearer = post("/v1/graphql", TestTokens.bearer());

        cold.filter(bearer, chain).block();

        assertThat(bearer.getResponse().getStatusCode().value()).isEqualTo(503);
        assertThat(body(bearer)).contains("\"code\":\"SERVICE_UNAVAILABLE\"");
        assertThat(passed.get()).isNull();

        cold.filter(MockServerWebExchange.from(MockServerHttpRequest.post("/v1/auth/login")), chain).block();
        assertThat(passed.get()).isNotNull();
    }

    @Test
    void theManagementServerIsNotChecked() {
        JwtFilter apiOnly = new JwtFilter(ROUTES, keys, checker(), errors(),
                new org.springframework.context.support.StaticApplicationContext(), meters);
        MockServerWebExchange exchange = post("/v1/graphql", null);   // its context is not the API's

        apiOnly.filter(exchange, chain).block();

        assertThat(passed.get()).isSameAs(exchange);
    }

    @Test
    void toServiceSetsOnlyTheCheckedIdentity() {   // AC-1: X-User-Id, X-Role, X-Token-Exp; the client's are gone
        MockServerWebExchange exchange = post("/v1/graphql", TestTokens.bearer());
        UUID user = UUID.randomUUID();
        exchange.getAttributes().put(JwtFilter.IDENTITY, new TokenChecker.Accepted(user, "SUPER_ADMIN", 1798400000L));
        HttpHeaders fromClient = new HttpHeaders();
        fromClient.set("X-User-Id", "someone-else");
        fromClient.set("X-Role", "SUPER_ADMIN");
        fromClient.set("X-Token-Exp", "9999999999");

        HttpHeaders out = new ForwardedHeadersFilter.ToService().filter(fromClient, exchange);

        assertThat(out.get("X-User-Id")).containsExactly(user.toString());
        assertThat(out.get("X-Role")).containsExactly("SUPER_ADMIN");
        assertThat(out.get("X-Token-Exp")).containsExactly("1798400000");

        HttpHeaders unchecked = new ForwardedHeadersFilter.ToService().filter(fromClient,
                MockServerWebExchange.from(MockServerHttpRequest.post("/v1/auth/login")));
        assertThat(unchecked.containsHeader("X-User-Id")).isFalse();
        assertThat(unchecked.containsHeader("X-Role")).isFalse();
        assertThat(unchecked.containsHeader("X-Token-Exp")).isFalse();
    }

    @Test
    void theFilterComesAfterTheRouteCheckAndBeforeTheBodyLimit() {
        assertThat(JwtFilter.ORDER).isGreaterThan(ContractRouteFilter.ORDER).isLessThan(BodyLimitFilter.ORDER);
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private JwksKeys keysAt(String url) {
        return new JwksKeys(URI.create(url), new JwtProperties.Jwks(300, 30), Duration.ofSeconds(5), Clock.systemUTC(),
                meters);
    }

    private JwtFilter filter(JwksKeys with) {
        return new JwtFilter(ROUTES, with, checker(), errors(), null, meters);
    }

    private static TokenChecker checker() {
        return new TokenChecker(new JwtProperties.Jwt(5, 900), Clock.systemUTC());
    }

    private GatewayErrors errors() {
        return new GatewayErrors(JsonMapper.builder().build(), meters);
    }

    private static MockServerWebExchange post(String path, String authorization) {
        MockServerHttpRequest.BaseBuilder<?> request = MockServerHttpRequest.post(path);
        if (authorization != null) {
            request.header(HttpHeaders.AUTHORIZATION, authorization);
        }
        return MockServerWebExchange.from(request);
    }

    private static java.util.Map<String, Object> withKid(String kid) {
        java.util.Map<String, Object> header = TokenCheckerTest.header();
        header.put("kid", kid);
        return header;
    }

    private static String body(MockServerWebExchange exchange) {
        return exchange.getResponse().getBodyAsString().block();
    }

    private double rejected(String reason) {
        var counter = meters.find(JwtFilter.REJECTED_METRIC).tag("reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }
}
