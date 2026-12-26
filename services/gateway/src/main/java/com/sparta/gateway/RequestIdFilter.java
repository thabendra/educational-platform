package com.sparta.gateway;

import java.util.regex.Pattern;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.sparta.platform.core.id.Ids;

import reactor.core.publisher.Mono;

/**
 * The request id (NFR-MA-01), the gateway's first filter: the client's X-Request-Id is kept only when it is a valid
 * UUID, otherwise a new UUIDv7 replaces it. The service gets it as X-Request-Id, and every reply carries it, the
 * gateway's own errors included. Only valid UUIDs go on, so the header cannot inject text into the logs.
 */
@Component
@Order(RequestIdFilter.ORDER)
public class RequestIdFilter implements WebFilter {

    static final int ORDER = Ordered.HIGHEST_PRECEDENCE;
    public static final String HEADER = "X-Request-Id";
    public static final String ATTRIBUTE = RequestIdFilter.class.getName() + ".requestId";

    private static final Pattern UUID_TEXT =
            Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String id = acceptOrCreate(exchange.getRequest().getHeaders().getFirst(HEADER));
        exchange.getAttributes().put(ATTRIBUTE, id);
        exchange.getResponse().beforeCommit(() -> {
            exchange.getResponse().getHeaders().set(HEADER, id);
            return Mono.empty();
        });
        return chain.filter(exchange.mutate().request(r -> r.headers(h -> h.set(HEADER, id))).build());
    }

    /** The given id when it is a valid UUID, otherwise a new UUIDv7. */
    static String acceptOrCreate(String given) {
        return given != null && UUID_TEXT.matcher(given).matches() ? given : Ids.newId().toString();
    }

    /** This request's id; null only when the filter did not run. */
    public static String of(ServerWebExchange exchange) {
        return exchange.getAttribute(ATTRIBUTE);
    }
}
