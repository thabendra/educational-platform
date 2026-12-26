package com.sparta.gateway;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import org.springframework.context.ApplicationContext;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.sparta.platform.core.error.ErrorCode;

import reactor.core.publisher.Mono;

/**
 * Only contract routes exist (GW-01): before Spring Cloud Gateway picks a route, the path is checked and normalised,
 * then looked up in the {@link RouteTable}. An unknown path is 404 NOT_FOUND, a known path with another method 405
 * METHOD_NOT_ALLOWED with Allow; no service sees either.
 *
 * <p>Path tricks (AC-12): repeated slashes fold into one (//v1/auth is /v1/auth). Dot segments (. and ..) and
 * encoded slashes or backslashes (%2F, %5C) are refused with 404, never resolved: /v1/auth/../graphql must not reach
 * GraphQL by a side door.
 *
 * <p>Only requests to the API port: the management server (8081, health probes) runs the same web filters, and its
 * requests carry its own application context.
 */
@Component
@Order(ContractRouteFilter.ORDER)
public class ContractRouteFilter implements WebFilter {

    /** Early, but after the filters later steps put first (request id, client IP). */
    static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 100;

    private final RouteTable routes;
    private final GatewayErrors errors;
    private final ApplicationContext apiContext;

    public ContractRouteFilter(RouteTable routes, GatewayErrors errors, ApplicationContext apiContext) {
        this.routes = routes;
        this.errors = errors;
        this.apiContext = apiContext;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (exchange.getApplicationContext() != apiContext) {
            return chain.filter(exchange);   // the management server
        }
        String raw = exchange.getRequest().getURI().getRawPath();
        String path = normalise(raw);
        if (path == null) {
            return errors.write(exchange, ErrorCode.NOT_FOUND);
        }
        RouteTable.Match match = routes.match(path, exchange.getRequest().getMethod().name());
        if (match.unknownPath()) {
            return errors.write(exchange, ErrorCode.NOT_FOUND);
        }
        if (!match.found()) {
            exchange.getResponse().getHeaders().set(HttpHeaders.ALLOW, String.join(", ", match.allowed()));
            return errors.write(exchange, ErrorCode.METHOD_NOT_ALLOWED);
        }
        if (!path.equals(raw)) {
            exchange = exchange.mutate().request(r -> r.path(path)).build();
        }
        return chain.filter(exchange);
    }

    /** The path with repeated slashes folded, or null when it must be refused (dot segments, encoded slashes). */
    static String normalise(String raw) {
        if (raw == null || raw.isEmpty() || raw.charAt(0) != '/' || raw.indexOf('\\') >= 0) {
            return null;
        }
        String folded = raw.replaceAll("/{2,}", "/");
        for (String segment : folded.substring(1).split("/", -1)) {
            String lower = segment.toLowerCase(Locale.ROOT);
            if (lower.contains("%2f") || lower.contains("%5c")) {
                return null;
            }
            String decoded;
            try {
                decoded = URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                return null;   // a broken %-escape
            }
            if (decoded.equals(".") || decoded.equals("..")) {
                return null;
            }
        }
        return folded;
    }
}
