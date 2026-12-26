package com.sparta.gateway;

import java.nio.charset.StandardCharsets;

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

import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/**
 * The gateway's own error replies (GW-01): the Error shape of common.yaml with a catalogue code (CON-03), never
 * Spring's default body. Errors from the services pass through unchanged; they are not exceptions here.
 */
@Component
@Order(-2)   // before Spring Boot's default error handler (-1)
public class GatewayErrors implements WebExceptionHandler {

    private final JsonMapper json;

    public GatewayErrors(JsonMapper json) {
        this.json = json;
    }

    /** Writes the error reply; the response must not be committed yet. */
    public Mono<Void> write(ServerWebExchange exchange, ErrorCode code) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatusCode.valueOf(code.httpStatus()));
        response.getHeaders().setContentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8));
        String requestId = exchange.getRequest().getHeaders().getFirst("X-Request-Id");
        byte[] body = json.writeValueAsBytes(RestErrorMapper.toReply(code, null, null, requestId));
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
    }

    /** Anything that went wrong inside the gateway: the nearest catalogue code, else INTERNAL_ERROR. */
    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable error) {
        if (exchange.getResponse().isCommitted()) {
            return Mono.error(error);
        }
        int status = error instanceof ResponseStatusException e ? e.getStatusCode().value() : 500;
        return write(exchange, codeFor(status));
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
