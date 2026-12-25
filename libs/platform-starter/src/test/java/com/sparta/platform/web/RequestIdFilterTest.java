package com.sparta.platform.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.FilterChain;

import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RequestIdFilterTest {

    private final InFlightRequests inFlight = new InFlightRequests();
    private final RequestIdFilter filter = new RequestIdFilter(inFlight);

    @Test
    void keepsAValidId() throws Exception {
        String given = "0190f5c2-1d2e-7a3b-8c4d-5e6f7a8b9c0d";
        var result = run(given);
        assertThat(result.response.getHeader("X-Request-Id")).isEqualTo(given);
        assertThat(result.mdcDuringChain).isEqualTo(given);
    }

    @Test
    void createsAUuidV7WhenMissing() throws Exception {
        var result = run(null);
        String id = result.response.getHeader("X-Request-Id");
        assertThat(UUID.fromString(id).version()).isEqualTo(7);
        assertThat(result.mdcDuringChain).isEqualTo(id);
    }

    @Test
    void replacesAnInvalidId() throws Exception {
        // Not hex: a new random UUID can never contain it (it once contained "abc" by chance).
        var result = run("not-a-uuid!");
        String id = result.response.getHeader("X-Request-Id");
        assertThat(id).isNotEqualTo("not-a-uuid!");
        assertThat(RequestIds.isValid(id)).isTrue();
        assertThat(result.mdcDuringChain).isEqualTo(id).doesNotContain("not-a-uuid");
    }

    @Test
    void replacesAnIdWithInjectedText() throws Exception {
        var result = run("0190f5c2-1d2e-7a3b-8c4d-5e6f7a8b9c0d\n{\"level\":\"ERROR\"}");
        assertThat(result.response.getHeader("X-Request-Id")).doesNotContain("ERROR");
    }

    @Test
    void addsNoStoreAndCleansUp() throws Exception {
        var result = run(null);
        assertThat(result.response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(result.inFlightDuringChain).isEqualTo(1);
        assertThat(inFlight.current()).isZero();
        assertThat(MDC.get(RequestIds.MDC_KEY)).isNull();
    }

    @Test
    void newIdsAreV7AndOrderedByTime() throws InterruptedException {
        String first = RequestIds.newId();
        Thread.sleep(2);
        String second = RequestIds.newId();
        assertThat(UUID.fromString(first).version()).isEqualTo(7);
        assertThat(UUID.fromString(first).variant()).isEqualTo(2);
        assertThat(first.compareTo(second)).isNegative();
    }

    private record Result(MockHttpServletResponse response, String mdcDuringChain, int inFlightDuringChain) {
    }

    private Result run(String header) throws Exception {
        var request = new MockHttpServletRequest("GET", "/x");
        if (header != null) {
            request.addHeader("X-Request-Id", header);
        }
        var response = new MockHttpServletResponse();
        AtomicReference<String> mdc = new AtomicReference<>();
        AtomicReference<Integer> count = new AtomicReference<>();
        FilterChain chain = (req, res) -> {
            mdc.set(MDC.get(RequestIds.MDC_KEY));
            count.set(inFlight.current());
        };
        filter.doFilter(request, response, chain);
        return new Result(response, mdc.get(), count.get());
    }
}
