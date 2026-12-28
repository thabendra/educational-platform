package com.sparta.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Path normalisation before routing (GW-01 edge cases, AC-12); no query string on the realtime routes (GW-04). */
class ContractRouteFilterTest {

    @ParameterizedTest
    @CsvSource({
            "/v1/auth/login, /v1/auth/login",
            "//v1/auth/login, /v1/auth/login",
            "/v1//auth///login, /v1/auth/login",
            "/.well-known/jwks.json, /.well-known/jwks.json",
            "/v1/uploads/0193ab00-0000-7000-8000-000000000001, /v1/uploads/0193ab00-0000-7000-8000-000000000001",
    })
    void repeatedSlashesFoldIntoOne(String raw, String normalised) {
        assertThat(ContractRouteFilter.normalise(raw)).isEqualTo(normalised);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/v1/auth/..%2F..%2Fgraphql",   // AC-12
            "/v1/auth/../graphql",
            "/v1/auth/./login",
            "/v1/auth/%2e%2e/graphql",
            "/v1/auth/%2E/login",
            "/v1/uploads/a%2fb",
            "/v1/uploads/a%5Cb",
            "/v1/uploads/a\\b",
            "/v1/uploads/%zz",
            "v1/auth/login",
            "",
    })
    void dotSegmentsAndEncodedSlashesAreRefused(String raw) {
        assertThat(ContractRouteFilter.normalise(raw)).isNull();
    }

    static RouteTable.Route route(String kind) {
        return new RouteTable.Route("r", kind, "/v1/x", List.of("GET"), "chat", null, "none", false, List.of(),
                RouteTable.pattern("/v1/x"));
    }

    @ParameterizedTest
    @CsvSource(nullValues = "NULL", value = {
            "token=abc, token",   // AC-3
            "token, token",
            "a=1&token=2, a",
            "x&y=1, x",
            "%74oken=abc, token",
            "'', query",
            "=abc, query",
            "%zz=1, query",
    })
    void aQueryStringOnARealtimeRouteIsRefusedNamingItsFirstParameter(String query, String field) {   // GW-04
        assertThat(ContractRouteFilter.queryField(route("websocket"), query)).isEqualTo(field);
        assertThat(ContractRouteFilter.queryField(route("sse"), query)).isEqualTo(field);
    }

    @Test
    void otherRoutesAndRequestsWithoutAQueryGoOn() {
        assertThat(ContractRouteFilter.queryField(route("websocket"), null)).isNull();
        assertThat(ContractRouteFilter.queryField(route("sse"), null)).isNull();
        assertThat(ContractRouteFilter.queryField(route("rest"), "token=abc")).isNull();
    }

    @Test
    void theRealtimeRoutesOfTheRouteFileAreChecked() {
        RouteTable table = RouteTable.load();
        assertThat(ContractRouteFilter.queryField(table.match("/v1/chat/ws", "GET").route(), "token=a")).isEqualTo("token");
        assertThat(ContractRouteFilter.queryField(table.match("/v1/notifications/stream", "GET").route(), "t=1"))
                .isEqualTo("t");
    }
}
