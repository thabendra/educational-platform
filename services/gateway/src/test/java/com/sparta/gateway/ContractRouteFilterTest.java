package com.sparta.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Path normalisation before routing (GW-01 edge cases, AC-12). */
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
}
