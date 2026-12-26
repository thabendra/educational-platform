package com.sparta.gateway;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.sparta.platform.core.error.ErrorCode;

import reactor.core.publisher.Mono;

/**
 * CORS (GW-01 step 3, AC-7): only the origins of sparta.gateway.cors.allowed-origins, exactly; the methods, headers
 * and preflight cache of common.yaml's x-transport-policy (from the route file). No credentials, except the routes
 * marked corsCredentials (stream access, A-35), which answer Access-Control-Allow-Credentials: true.
 * <ul>
 *   <li>A preflight (OPTIONS with Origin and Access-Control-Request-Method) is answered here, before routing: 204
 *       with the CORS headers when the origin, method and headers are allowed, else 403 FORBIDDEN without any.</li>
 *   <li>Another request from an allowed origin gets Access-Control-Allow-Origin and the exposed headers; from any
 *       other origin it goes on without CORS headers, and the browser keeps the reply from the page.</li>
 * </ul>
 * CORS headers a service sent are always dropped: the gateway alone decides.
 */
@Component
@Order(GatewayCorsFilter.ORDER)
public class GatewayCorsFilter implements WebFilter {

    static final int ORDER = ForwardedHeadersFilter.ORDER + 40;

    private final Set<String> origins;
    private final RouteTable routes;
    private final RouteTable.Cors cors;
    private final Set<String> allowedHeaders = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    private final GatewayErrors errors;

    public GatewayCorsFilter(GatewayProperties properties, RouteTable routes, GatewayErrors errors) {
        this.origins = Set.copyOf(properties.cors().allowedOrigins());
        this.routes = routes;
        this.cors = routes.cors();
        this.allowedHeaders.addAll(cors.allowedHeaders());
        this.errors = errors;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        HttpHeaders request = exchange.getRequest().getHeaders();
        String origin = request.getOrigin();
        ServerHttpResponse response = exchange.getResponse();
        if (origin == null) {
            response.beforeCommit(() -> dropServiceCors(response));
            return chain.filter(exchange);
        }
        String requestedMethod = request.getFirst(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD);
        if (HttpMethod.OPTIONS.equals(exchange.getRequest().getMethod()) && requestedMethod != null) {
            return preflight(exchange, origin, requestedMethod, request.getAccessControlRequestHeaders());
        }
        boolean allowed = origins.contains(origin);
        boolean credentials = allowed && credentials(exchange, exchange.getRequest().getMethod().name());
        response.beforeCommit(() -> {
            dropServiceCors(response);
            HttpHeaders headers = response.getHeaders();
            headers.add(HttpHeaders.VARY, HttpHeaders.ORIGIN);
            if (allowed) {
                headers.setAccessControlAllowOrigin(origin);
                headers.setAccessControlExposeHeaders(cors.exposedHeaders());
                if (credentials) {
                    headers.setAccessControlAllowCredentials(true);
                }
            }
            return Mono.empty();
        });
        return chain.filter(exchange);
    }

    private Mono<Void> preflight(ServerWebExchange exchange, String origin, String method, List<String> headers) {
        String upper = method.strip().toUpperCase(Locale.ROOT);
        boolean allowed = origins.contains(origin) && cors.methods().contains(upper)
                && headers.stream().map(String::strip).filter(h -> !h.isEmpty()).allMatch(allowedHeaders::contains);
        HttpHeaders reply = exchange.getResponse().getHeaders();
        reply.add(HttpHeaders.VARY, HttpHeaders.ORIGIN);
        reply.add(HttpHeaders.VARY, HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD);
        reply.add(HttpHeaders.VARY, HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS);
        if (!allowed) {
            return errors.write(exchange, ErrorCode.FORBIDDEN);
        }
        reply.setAccessControlAllowOrigin(origin);
        reply.setAccessControlAllowMethods(cors.methods().stream().map(HttpMethod::valueOf).toList());
        reply.setAccessControlAllowHeaders(cors.allowedHeaders());
        reply.setAccessControlMaxAge(cors.maxAgeSec());
        if (credentials(exchange, upper)) {
            reply.setAccessControlAllowCredentials(true);
        }
        exchange.getResponse().setStatusCode(HttpStatus.NO_CONTENT);
        return exchange.getResponse().setComplete();
    }

    /** True when the request's path and this method are a route marked corsCredentials. */
    private boolean credentials(ServerWebExchange exchange, String method) {
        String path = ContractRouteFilter.normalise(exchange.getRequest().getURI().getRawPath());
        RouteTable.Match match = path == null ? null : routes.match(path, method);
        return match != null && match.found() && match.route().corsCredentials();
    }

    private static Mono<Void> dropServiceCors(ServerHttpResponse response) {
        response.getHeaders().headerNames().stream()
                .filter(name -> name.toLowerCase(Locale.ROOT).startsWith("access-control-")).toList()
                .forEach(response.getHeaders()::remove);
        return Mono.empty();
    }
}
