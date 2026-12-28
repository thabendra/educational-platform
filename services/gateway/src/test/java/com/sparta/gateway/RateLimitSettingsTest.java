package com.sparta.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** Every limit the route table names is a number above 0, read once; else the gateway does not start (GW-03). */
class RateLimitSettingsTest {

    static RouteTable table(String setting) {
        Map<String, Object> route = new HashMap<>(RouteTableTest.route("account.startSignup", "/v1/signups", "POST"));
        route.put("limits", List.of(Map.of("bucket", "op", "subject", "ip", "setting", setting)));
        return RouteTable.parse(Map.of("routes", List.of(route)));
    }

    @Test
    void aNamedLimitIsReadFromItsSetting() {
        var settings = new RateLimitSettings(table("account.signup.per-ip-per-min"),
                new MockEnvironment().withProperty("sparta.account.signup.per-ip-per-min", "10"));

        assertThat(settings.limit("account.signup.per-ip-per-min")).isEqualTo(10);
    }

    @Test
    void aMissingSettingStopsTheStartNamingIt() {
        assertThatThrownBy(() -> new RateLimitSettings(table("account.signup.per-ip-per-mni"), new MockEnvironment()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sparta.account.signup.per-ip-per-mni")
                .hasMessageContaining("account.startSignup");
    }

    @Test
    void aLimitOfZeroStopsTheStart() {
        assertThatThrownBy(() -> new RateLimitSettings(table("x.limit"),
                new MockEnvironment().withProperty("sparta.x.limit", "0"))).hasMessageContaining("above 0");
    }

    @Test
    void aSettingNoRouteNamesIsAMistake() {
        var settings = new RateLimitSettings(table("x.limit"),
                new MockEnvironment().withProperty("sparta.x.limit", "5"));

        assertThatThrownBy(() -> settings.limit("y.limit")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aPathParameterIsTheSegmentInItsPlace() {
        assertThat(RateLimitFilter.parameter("/v1/videos/{videoId}/stream-access", "/v1/videos/abc/stream-access",
                "{videoId}")).isEqualTo("abc");
        assertThat(RateLimitFilter.parameter("/v1/uploads/{uploadId}/part-urls", "/v1/uploads/u-1/part-urls",
                "{uploadId}")).isEqualTo("u-1");
        assertThatThrownBy(() -> RateLimitFilter.parameter("/v1/uploads", "/v1/uploads", "{uploadId}"))
                .isInstanceOf(IllegalStateException.class);
    }
}
