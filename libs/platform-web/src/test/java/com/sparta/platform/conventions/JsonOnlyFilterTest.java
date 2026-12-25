package com.sparta.platform.conventions;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import com.sparta.platform.error.ErrorReplies;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import tools.jackson.databind.json.JsonMapper;

/** CON-04 AC-9: which request bodies pass the JSON-only check. */
class JsonOnlyFilterTest {

    private final JsonOnlyFilter filter = new JsonOnlyFilter(new ErrorReplies(JsonMapper.builder().build()));

    @ParameterizedTest
    @ValueSource(strings = {
            "application/json",
            "application/json;charset=UTF-8",
            "application/json; charset=utf-8",
            "APPLICATION/JSON; Charset=\"UTF-8\"",
            "application/json; charset=utf-8; boundary=ignored",
    })
    void jsonInUtf8Passes(String contentType) {
        assertThat(JsonOnlyFilter.isJsonUtf8(contentType)).isTrue();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "text/plain",
            "application/x-www-form-urlencoded",
            "multipart/form-data; boundary=x",
            "application/xml",
            "application/json; charset=ISO-8859-1",
            "application/json; charset=utf-16",
            "application/merge-patch+json",
            "application/graphql-response+json",
            "json",
            "   ",
    })
    void anythingElseIsRefused(String contentType) {
        assertThat(JsonOnlyFilter.isJsonUtf8(contentType)).isFalse();
    }

    @Test
    void aFormPostIs415WithTheErrorBody() throws Exception {
        var request = post("application/x-www-form-urlencoded", "email=a@b.c");
        var response = new MockHttpServletResponse();
        var chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(415);
        assertThat(response.getContentAsString()).contains("\"code\":\"UNSUPPORTED_MEDIA_TYPE\"")
                .contains("\"message\":\"The request format isn't supported.\"");
        assertThat(response.getHeader("X-Request-Id")).isNotBlank();
        assertThat(chain.getRequest()).as("the controller is never reached").isNull();
    }

    @Test
    void jsonGoesOn() throws Exception {
        var chain = new MockFilterChain();

        filter.doFilter(post("application/json", "{}"), new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    void noBodyIsNotChecked() throws Exception {
        var get = new MockHttpServletRequest("GET", "/x");
        var emptyPost = new MockHttpServletRequest("POST", "/x/actions/run");
        emptyPost.setContentType("text/plain");
        for (var request : new MockHttpServletRequest[] {get, emptyPost}) {
            var chain = new MockFilterChain();
            filter.doFilter(request, new MockHttpServletResponse(), chain);
            assertThat(chain.getRequest()).isNotNull();
        }
    }

    @Test
    void aChunkedBodyWithoutLengthIsChecked() throws Exception {
        var request = new MockHttpServletRequest("POST", "/x");
        request.addHeader("Transfer-Encoding", "chunked");
        request.setContentType("text/plain");
        var response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(415);
    }

    private static MockHttpServletRequest post(String contentType, String body) {
        var request = new MockHttpServletRequest("POST", "/x");
        request.setContentType(contentType);
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        return request;
    }
}
