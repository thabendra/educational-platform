package com.sparta.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

/** Only JSON bodies pass the gateway (CON-04). */
class BodyLimitFilterTest {

    @Test
    void jsonWithOrWithoutACharsetIsJson() {
        assertThat(BodyLimitFilter.isJson(MediaType.APPLICATION_JSON)).isTrue();
        assertThat(BodyLimitFilter.isJson(MediaType.parseMediaType("application/json; charset=utf-8"))).isTrue();
        assertThat(BodyLimitFilter.isJson(MediaType.parseMediaType("Application/JSON"))).isTrue();
    }

    @Test
    void everythingElseIsNot() {
        assertThat(BodyLimitFilter.isJson(null)).isFalse();
        assertThat(BodyLimitFilter.isJson(MediaType.TEXT_PLAIN)).isFalse();
        assertThat(BodyLimitFilter.isJson(MediaType.APPLICATION_FORM_URLENCODED)).isFalse();
        assertThat(BodyLimitFilter.isJson(MediaType.parseMediaType("application/problem+json"))).isFalse();
        assertThat(BodyLimitFilter.isJson(MediaType.MULTIPART_FORM_DATA)).isFalse();
    }
}
