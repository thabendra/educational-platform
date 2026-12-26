package com.sparta.gateway;

import java.util.concurrent.atomic.AtomicLong;

import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.sparta.platform.core.error.ErrorCode;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The body checks, after the route match (GW-01 step 5), from common.yaml's x-transport-policy:
 * <ul>
 *   <li>at most sparta.gateway.max-body-bytes (1 MB): a larger Content-Length is 413 PAYLOAD_TOO_LARGE before the
 *       service is called (AC-4); a body without a length is counted as it streams and stopped past the limit;</li>
 *   <li>a body must be application/json (CON-04), else 415 UNSUPPORTED_MEDIA_TYPE. Upload bytes go to S3, never
 *       through the gateway.</li>
 * </ul>
 */
@Component
@Order(BodyLimitFilter.ORDER)
public class BodyLimitFilter implements WebFilter {

    static final int ORDER = ContractRouteFilter.ORDER + 100;

    private final long maxBytes;
    private final GatewayErrors errors;

    public BodyLimitFilter(GatewayProperties properties, GatewayErrors errors) {
        this.maxBytes = properties.maxBodyBytes();
        this.errors = errors;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        HttpHeaders headers = exchange.getRequest().getHeaders();
        long length = headers.getContentLength();
        boolean chunked = headers.getValuesAsList(HttpHeaders.TRANSFER_ENCODING).stream()
                .anyMatch(v -> v.toLowerCase(java.util.Locale.ROOT).contains("chunked"));
        if (length <= 0 && !chunked) {
            return chain.filter(exchange);   // no body
        }
        if (length > maxBytes) {
            return errors.write(exchange, ErrorCode.PAYLOAD_TOO_LARGE);
        }
        if (!isJson(headers.getContentType())) {
            return errors.write(exchange, ErrorCode.UNSUPPORTED_MEDIA_TYPE);
        }
        return chain.filter(exchange.mutate().request(limited(exchange.getRequest(), maxBytes)).build());
    }

    static boolean isJson(MediaType type) {
        return type != null && "application".equalsIgnoreCase(type.getType()) && "json".equalsIgnoreCase(type.getSubtype());
    }

    /** The request whose body fails with 413 once more than maxBytes have streamed in. */
    static ServerHttpRequest limited(ServerHttpRequest request, long maxBytes) {
        return new ServerHttpRequestDecorator(request) {
            @Override
            public Flux<DataBuffer> getBody() {
                AtomicLong seen = new AtomicLong();
                return super.getBody().map(buffer -> {
                    if (seen.addAndGet(buffer.readableByteCount()) > maxBytes) {
                        DataBufferUtils.release(buffer);
                        throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE);
                    }
                    return buffer;
                });
            }
        };
    }
}
