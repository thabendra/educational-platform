package com.sparta.gateway;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.sparta.gateway.TokenChecker.Accepted;
import com.sparta.gateway.TokenChecker.Reason;
import com.sparta.gateway.TokenChecker.Rejected;
import com.sparta.gateway.TokenChecker.Unverified;
import com.sparta.platform.core.error.ErrorCode;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import reactor.core.publisher.Mono;

/**
 * The access token check (GW-02) on every route the route table marks bearer; public and upload-credential routes
 * pass untouched (Video checks X-Upload-Token itself, A-12). Right after the route check and before the body limit,
 * so a bad token is refused before a body is read, and the rate limits (GW-03) see the user.
 *
 * <p>The rules are {@link TokenChecker}'s, the keys {@link JwksKeys}'. A refused token is 401 AUTH_REQUIRED (the
 * catalogue's code for gRPC UNAUTHENTICATED, "Please log in again.", retry REFRESH) with WWW-Authenticate: Bearer
 * when there was no usable header, Bearer error="invalid_token" for any bad token; the reply never says why, only
 * gateway_jwt_rejected_total{reason} does. With no keys at all (a cold start while Account is down) bearer routes
 * are 503 SERVICE_UNAVAILABLE.
 *
 * <p>An accepted token's identity goes on the exchange ({@link #IDENTITY}); {@link ForwardedHeadersFilter.ToService}
 * writes X-User-Id, X-Role and X-Token-Exp from it after it removed the client's own copies. Neither the token nor
 * the Authorization header is ever logged here; the header goes on to the service as it came (D2 a).
 */
@Component
@Order(JwtFilter.ORDER)
public class JwtFilter implements WebFilter {

    /** After the route check (404, 405), before the body limit. */
    static final int ORDER = ContractRouteFilter.ORDER + 50;
    /** The checked identity (a {@link Accepted}) of the request, for the headers to the service. */
    public static final String IDENTITY = JwtFilter.class.getName() + ".identity";
    static final String REJECTED_METRIC = "gateway.jwt.rejected";
    static final String BEARER = "bearer";

    private final RouteTable routes;
    private final JwksKeys keys;
    private final TokenChecker checker;
    private final GatewayErrors errors;
    private final ApplicationContext apiContext;
    private final MeterRegistry meters;
    private final Map<Reason, Counter> rejected = new ConcurrentHashMap<>();

    @Autowired
    public JwtFilter(RouteTable routes, JwksKeys keys, JwtProperties properties, GatewayErrors errors,
            ApplicationContext apiContext, MeterRegistry meters) {
        this(routes, keys, new TokenChecker(properties.jwt(), Clock.systemUTC()), errors, apiContext, meters);
    }

    JwtFilter(RouteTable routes, JwksKeys keys, TokenChecker checker, GatewayErrors errors,
            ApplicationContext apiContext, MeterRegistry meters) {
        this.routes = routes;
        this.keys = keys;
        this.checker = checker;
        this.errors = errors;
        this.apiContext = apiContext;
        this.meters = meters;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (exchange.getApplicationContext() != apiContext || !bearer(exchange)) {
            return chain.filter(exchange);   // the management server, a public or an upload-credential route
        }
        if (!keys.hasKeys()) {
            return errors.write(exchange, ErrorCode.SERVICE_UNAVAILABLE);
        }
        return check(exchange.getRequest().getHeaders().get(HttpHeaders.AUTHORIZATION))
                .flatMap(result -> switch (result) {
                    case Accepted identity -> {
                        exchange.getAttributes().put(IDENTITY, identity);
                        yield chain.filter(exchange);
                    }
                    case Rejected refusal -> refuse(exchange, refusal.reason());
                });
    }

    private boolean bearer(ServerWebExchange exchange) {
        RouteTable.Match match = routes.match(exchange.getRequest().getPath().value(),
                exchange.getRequest().getMethod().name());
        return match.found() && BEARER.equals(match.route().auth());
    }

    /** Read, find the key of the kid (maybe one fetch), verify. */
    Mono<TokenChecker.Result> check(List<String> authorization) {
        return switch (checker.read(authorization)) {
            case Rejected refusal -> Mono.just(refusal);
            case Unverified token -> keys.find(token.kid())
                    .map(key -> key.<TokenChecker.Result>map(k -> checker.verify(token, k))
                            .orElseGet(() -> new Rejected(Reason.KID)));
        };
    }

    private Mono<Void> refuse(ServerWebExchange exchange, Reason reason) {
        rejected.computeIfAbsent(reason, r -> Counter.builder(REJECTED_METRIC).tag("reason", r.tag())
                .description("Access tokens the gateway refused").register(meters)).increment();
        exchange.getResponse().getHeaders().set(HttpHeaders.WWW_AUTHENTICATE,
                reason.invalidToken() ? "Bearer error=\"invalid_token\"" : "Bearer");
        return errors.write(exchange, ErrorCode.AUTH_REQUIRED);
    }

    /** The identity of a request this filter accepted, if any. */
    static Optional<Accepted> identity(ServerWebExchange exchange) {
        return Optional.ofNullable(exchange.getAttribute(IDENTITY));
    }
}
