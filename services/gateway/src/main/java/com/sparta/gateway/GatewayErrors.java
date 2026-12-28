package com.sparta.gateway;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.cloud.gateway.support.TimeoutException;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebExceptionHandler;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.RestErrorMapper;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/**
 * The gateway's own error replies (GW-01): the Error shape of common.yaml with a catalogue code (CON-03), never
 * Spring's default body. Errors from the services pass through unchanged; they are not exceptions here.
 *
 * <p>A target that could not be reached (GW-01): past the route's time limit 504 GATEWAY_TIMEOUT, a connection refused,
 * timed out or to an unknown host 503 SERVICE_UNAVAILABLE. Each one counts in
 * gateway_upstream_errors_total{route, kind=timeout|refused}; other routes are not touched (NFR-RE-05).
 */
@Component
@Order(-2)   // before Spring Boot's default error handler (-1)
public class GatewayErrors implements WebExceptionHandler {

    static final String UPSTREAM_ERRORS = "gateway.upstream.errors";

    /** Why a target could not be reached; the metric's kind tag. */
    enum Upstream {
        TIMEOUT, REFUSED;

        String tag() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    private final JsonMapper json;
    private final MeterRegistry meters;

    public GatewayErrors(JsonMapper json, MeterRegistry meters) {
        this.json = json;
        this.meters = meters;
    }

    /** Writes the error reply; the response must not be committed yet. */
    public Mono<Void> write(ServerWebExchange exchange, ErrorCode code) {
        return write(exchange, code, null);
    }

    /** Writes the error reply with its details (e.g. RATE_LIMITED's retryAfterSec). */
    public Mono<Void> write(ServerWebExchange exchange, ErrorCode code, Map<String, ?> details) {
        return write(exchange, code, null, details);
    }

    /** Writes the error reply about one field of the request (e.g. FIELD_INVALID's query parameter, GW-04). */
    public Mono<Void> write(ServerWebExchange exchange, ErrorCode code, String field, Map<String, ?> details) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatusCode.valueOf(code.httpStatus()));
        response.getHeaders().setContentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8));
        String requestId = RequestIdFilter.of(exchange);
        byte[] body = json.writeValueAsBytes(RestErrorMapper.toReply(code, field, details, requestId));
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
    }

    /** Anything that went wrong inside the gateway: the nearest catalogue code, else INTERNAL_ERROR. */
    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable error) {
        if (exchange.getResponse().isCommitted()) {
            return Mono.error(error);
        }
        Upstream upstream = upstream(error);
        if (upstream != null) {
            Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
            Counter.builder(UPSTREAM_ERRORS).description("Calls to a service that timed out or could not connect")
                    .tag("route", route == null ? "unknown" : route.getId()).tag("kind", upstream.tag())
                    .register(meters).increment();
            return write(exchange, upstream == Upstream.TIMEOUT ? ErrorCode.GATEWAY_TIMEOUT : ErrorCode.SERVICE_UNAVAILABLE);
        }
        int status = error instanceof ResponseStatusException e ? e.getStatusCode().value() : 500;
        return write(exchange, codeFor(status));
    }

    /** TIMEOUT or REFUSED when the error, or one of its causes, says the target was not reached; else null. */
    static Upstream upstream(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof TimeoutException) {
                return Upstream.TIMEOUT;   // Spring Cloud Gateway's response timeout (then a 504 ResponseStatusException)
            }
            if (t instanceof ConnectException || t instanceof UnknownHostException) {
                return Upstream.REFUSED;   // Netty's connect timeout is a ConnectException too
            }
        }
        return null;
    }

    static ErrorCode codeFor(int status) {
        return switch (status) {
            case 404 -> ErrorCode.NOT_FOUND;
            case 405 -> ErrorCode.METHOD_NOT_ALLOWED;
            case 413 -> ErrorCode.PAYLOAD_TOO_LARGE;
            case 415 -> ErrorCode.UNSUPPORTED_MEDIA_TYPE;
            case 503 -> ErrorCode.SERVICE_UNAVAILABLE;
            case 504 -> ErrorCode.GATEWAY_TIMEOUT;
            default -> ErrorCode.INTERNAL_ERROR;
        };
    }
}
