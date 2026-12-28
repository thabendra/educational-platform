package com.sparta.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** Which route a request takes (GW-01): one per contract operation, else 404 or 405 with the allowed methods. */
class RouteTableTest {

    static final RouteTable TABLE = RouteTable.parse(Map.of("routes", List.of(
            route("video.getUpload", "/v1/uploads/{uploadId}", "GET"),
            route("video.cancelUpload", "/v1/uploads/{uploadId}", "DELETE"),
            route("video.completeUpload", "/v1/uploads/{uploadId}/complete", "POST"),
            route("account.login", "/v1/auth/login", "POST"))));

    static Map<String, Object> route(String id, String path, String method) {
        return Map.of("id", id, "kind", "http", "path", path, "methods", List.of(method), "target", "x",
                "timeoutMs", 10000, "auth", "none");
    }

    @Test
    void aKnownPathAndMethodFindsItsRoute() {
        assertThat(TABLE.match("/v1/uploads/abc/complete", "POST").route().id()).isEqualTo("video.completeUpload");
        assertThat(TABLE.match("/v1/uploads/abc", "DELETE").route().id()).isEqualTo("video.cancelUpload");
    }

    @Test
    void aKnownPathWithAnotherMethodListsTheAllowedOnes() {   // AC-3
        RouteTable.Match match = TABLE.match("/v1/uploads/abc", "POST");

        assertThat(match.found()).isFalse();
        assertThat(match.unknownPath()).isFalse();
        assertThat(match.allowed()).containsExactly("DELETE", "GET");
        assertThat(TABLE.match("/v1/auth/login", "GET").allowed()).containsExactly("POST");
    }

    @Test
    void anUnknownPathIsUnknown() {   // AC-2
        assertThat(TABLE.match("/v1/nothing", "GET").unknownPath()).isTrue();
        assertThat(TABLE.match("/v1/auth/login/more", "POST").unknownPath()).isTrue();
        assertThat(TABLE.match("/v1/auth", "POST").unknownPath()).isTrue();
    }

    @Test
    void aPathParameterIsExactlyOneSegment() {
        assertThat(TABLE.match("/v1/uploads/a/b", "GET").unknownPath()).isTrue();
        assertThat(TABLE.match("/v1/uploads/", "GET").unknownPath()).isTrue();
    }

    @Test
    void aRoutesLimitsAreReadInOrderAndARouteWithoutAnyHasNone() {   // GW-03
        Map<String, Object> signup = new HashMap<>(route("account.startSignup", "/v1/signups", "POST"));
        signup.put("limits", List.of(
                Map.of("bucket", "ip", "setting", "gateway.rate-limit.per-ip-public-per-min"),
                Map.of("bucket", "op", "subject", "ip", "setting", "account.signup.per-ip-per-min")));
        RouteTable table = RouteTable.parse(Map.of("routes", List.of(signup, route("account.getJwks", "/j", "GET"))));

        assertThat(table.match("/v1/signups", "POST").route().limits()).containsExactly(
                new RouteTable.Limit("ip", null, "gateway.rate-limit.per-ip-public-per-min"),
                new RouteTable.Limit("op", "ip", "account.signup.per-ip-per-min"));
        assertThat(table.match("/j", "GET").route().limits()).isEmpty();
    }

    @Test
    void literalSegmentsAreMatchedAsText() {
        assertThat(RouteTable.pattern("/.well-known/jwks.json").matcher("/.well-known/jwksXjson").matches()).isFalse();
        assertThat(RouteTable.pattern("/.well-known/jwks.json").matcher("/.well-known/jwks.json").matches()).isTrue();
    }

    @Test
    void theTableInTheJarHasEveryContractRoute() {
        RouteTable table = RouteTable.load();

        assertThat(table.routes()).hasSize(27);
        assertThat(table.match("/v1/graphql", "POST").route().target()).isEqualTo("graphql");
        assertThat(table.match("/v1/chat/ws", "GET").route().timeoutMs()).isNull();
        assertThat(table.match("/v1/signups", "POST").route().limits())   // GW-03 AC-2: 10 per IP over 60 per IP
                .extracting(RouteTable.Limit::setting)
                .containsExactly("gateway.rate-limit.per-ip-public-per-min", "account.signup.per-ip-per-min");
    }

    @Test
    void eachRouteGetsItsTimeLimitAndTheRealtimeRoutesNone() {   // AC-5
        RouteTable table = RouteTable.load();

        assertThat(GatewayRoutes.responseTimeout(table.match("/v1/auth/login", "POST").route())).isEqualTo(10_000);
        assertThat(GatewayRoutes.responseTimeout(table.match("/v1/uploads/x/complete", "POST").route())).isEqualTo(30_000);
        assertThat(GatewayRoutes.responseTimeout(table.match("/v1/chat/ws", "GET").route())).isEqualTo(-1);
        assertThat(GatewayRoutes.responseTimeout(table.match("/v1/notifications/stream", "GET").route())).isEqualTo(-1);
    }
}
