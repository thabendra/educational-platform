package com.sparta.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ConnectException;
import java.net.UnknownHostException;

import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.support.TimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.sparta.platform.core.error.ErrorCode;

/** The gateway's own errors use catalogue codes (CON-03). */
class GatewayErrorsTest {

    @Test
    void eachStatusTheGatewayAnswersHasItsCode() {
        assertThat(GatewayErrors.codeFor(404)).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(GatewayErrors.codeFor(405)).isEqualTo(ErrorCode.METHOD_NOT_ALLOWED);
        assertThat(GatewayErrors.codeFor(413)).isEqualTo(ErrorCode.PAYLOAD_TOO_LARGE);
        assertThat(GatewayErrors.codeFor(415)).isEqualTo(ErrorCode.UNSUPPORTED_MEDIA_TYPE);
        assertThat(GatewayErrors.codeFor(503)).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE);
        assertThat(GatewayErrors.codeFor(504)).isEqualTo(ErrorCode.GATEWAY_TIMEOUT);
        assertThat(GatewayErrors.codeFor(500)).isEqualTo(ErrorCode.INTERNAL_ERROR);
        assertThat(GatewayErrors.codeFor(418)).isEqualTo(ErrorCode.INTERNAL_ERROR);
    }

    @Test
    void aTargetThatWasNotReachedIsAnUpstreamError() {
        assertThat(GatewayErrors.upstream(new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "slow",
                new TimeoutException("Response took longer than timeout")))).isEqualTo(GatewayErrors.Upstream.TIMEOUT);
        assertThat(GatewayErrors.upstream(new RuntimeException(new ConnectException("Connection refused"))))
                .isEqualTo(GatewayErrors.Upstream.REFUSED);
        assertThat(GatewayErrors.upstream(new UnknownHostException("chat"))).isEqualTo(GatewayErrors.Upstream.REFUSED);
    }

    @Test
    void otherErrorsAreNot() {
        assertThat(GatewayErrors.upstream(new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE))).isNull();
        assertThat(GatewayErrors.upstream(new IllegalStateException("bug"))).isNull();
    }
}
