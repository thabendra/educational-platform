package com.sparta.platform.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.servlet.FilterChain;

import com.sparta.platform.error.ErrorCatalogue;
import com.sparta.platform.error.ErrorReplies;
import com.sparta.platform.testing.ErrorSchema;
import com.sparta.platform.web.MaxRequestSizeFilter.PayloadTooLargeException;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import tools.jackson.databind.json.JsonMapper;

class MaxRequestSizeFilterTest {

    private final MaxRequestSizeFilter filter =
            new MaxRequestSizeFilter(10, new ErrorReplies(ErrorCatalogue.load(), JsonMapper.builder().build()));

    @Test
    void refusesByContentLengthWithoutReadingTheBody() throws Exception {
        var request = new MockHttpServletRequest("POST", "/x");
        request.setContent(new byte[11]);
        var response = new MockHttpServletResponse();
        FilterChain chain = (req, res) -> {
            throw new AssertionError("the chain must not run");
        };

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getContentAsString()).contains("\"code\":\"PAYLOAD_TOO_LARGE\"");
        ErrorSchema.assertValid(response.getContentAsString());
    }

    @Test
    void stopsAStreamWithoutContentLengthAtTheLimit() {
        var request = new MockHttpServletRequest("POST", "/x") {
            @Override
            public long getContentLengthLong() {
                return -1;
            }
        };
        request.setContent(new byte[100]);
        FilterChain chain = (req, res) -> req.getInputStream().readAllBytes();

        assertThatThrownBy(() -> filter.doFilter(request, new MockHttpServletResponse(), chain))
                .isInstanceOf(PayloadTooLargeException.class);
    }

    @Test
    void letsSmallBodiesThrough() throws Exception {
        var request = new MockHttpServletRequest("POST", "/x");
        request.setContent(new byte[10]);
        var response = new MockHttpServletResponse();
        FilterChain chain = (req, res) -> assertThat(req.getInputStream().readAllBytes()).hasSize(10);

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
    }
}
