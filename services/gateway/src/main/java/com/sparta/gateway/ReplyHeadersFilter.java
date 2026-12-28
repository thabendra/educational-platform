package com.sparta.gateway;

import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import reactor.core.publisher.Mono;

/**
 * The headers of every reply (GW-01 step 8, AC-8; values of PLT-16), whoever wrote it: a service, or the gateway's
 * own errors. The gateway sets them over anything a service sent, so this is the one place that decides.
 * <ul>
 *   <li>Cache-Control: no-store; the JWKS's successful replies public, max-age=300 (keys are fetched often);</li>
 *   <li>Strict-Transport-Security, X-Content-Type-Options, Referrer-Policy and Content-Security-Policy;</li>
 *   <li>no Server header. Hop-by-hop headers of a service's reply are removed by Spring Cloud Gateway
 *       (RemoveHopByHopHeadersFilter).</li>
 *   <li>an SSE reply (text/event-stream) also gets X-Accel-Buffering: no (GW-04). Spring Cloud Gateway flushes each
 *       event of a streaming type at once, and the reply is never compressed (server.compression is off).</li>
 * </ul>
 * X-Request-Id comes from {@link RequestIdFilter}.
 */
@Component
@Order(ReplyHeadersFilter.ORDER)
public class ReplyHeadersFilter implements WebFilter {

    static final int ORDER = RequestIdFilter.ORDER + 1;
    /** The route whose successful replies may be cached (GW-01 reply headers rule). */
    static final String JWKS_ROUTE = "account.getJwks";
    static final String NO_STORE = "no-store";
    static final String JWKS_CACHE = "public, max-age=300";
    static final String HSTS = "max-age=31536000; includeSubDomains";
    static final String CSP = "default-src 'none'; frame-ancestors 'none'";
    /** ingress-nginx reads it from the gateway's reply and then sends each SSE event on at once (GW-04). */
    static final String NO_BUFFERING = "X-Accel-Buffering";

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        exchange.getResponse().beforeCommit(() -> {
            HttpStatusCode status = exchange.getResponse().getStatusCode();
            Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
            set(exchange.getResponse().getHeaders(), route == null ? null : route.getId(),
                    status == null || status.is2xxSuccessful());
            return Mono.empty();
        });
        return chain.filter(exchange);
    }

    static void set(HttpHeaders headers, String routeId, boolean success) {
        headers.remove(HttpHeaders.SERVER);
        headers.set(HttpHeaders.CACHE_CONTROL, JWKS_ROUTE.equals(routeId) && success ? JWKS_CACHE : NO_STORE);
        headers.set("Strict-Transport-Security", HSTS);
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("Content-Security-Policy", CSP);
        if (isEventStream(headers)) {
            headers.set(NO_BUFFERING, "no");
        }
    }

    /** A Server-Sent Events reply (the notification stream): text/event-stream, whatever its parameters. */
    static boolean isEventStream(HttpHeaders headers) {
        MediaType type;
        try {
            type = headers.getContentType();
        } catch (InvalidMediaTypeException e) {
            return false;
        }
        return type != null && MediaType.TEXT_EVENT_STREAM.isCompatibleWith(type);
    }
}
