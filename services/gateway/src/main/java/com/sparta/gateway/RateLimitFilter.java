package com.sparta.gateway;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import com.sparta.gateway.RateLimits.Bucket;
import com.sparta.gateway.RateLimits.Decision;
import com.sparta.gateway.TokenChecker.Accepted;
import com.sparta.platform.core.error.ErrorCode;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import reactor.core.publisher.Mono;

/**
 * The rate limits (GW-03, NFR-SE-06), after the token check: the request's buckets come from its route's limits
 * (the route table) with their subjects (the client IP, the user, a path parameter) and are checked and counted in
 * one Gateway Redis call. Allowed: RateLimit-Limit and RateLimit-Remaining of the tightest bucket on the reply (AC-5).
 * Refused: 429 RATE_LIMITED with Retry-After and details.retryAfterSec, the metric gateway_rate_limited_total and a
 * gateway.rate_limited log, at most once per bucket per minute, with userId or clientIpHash, never the IP itself.
 * Routes without limits (the JWKS, upload routes but part URLs) pass untouched; CORS preflights are answered before.
 *
 * <p>Gateway Redis unreachable: for now the request is allowed and a WARN logged; step 4 puts the in-memory
 * limiter there (never unlimited).
 */
@Component
@Order(RateLimitFilter.ORDER)
public class RateLimitFilter implements WebFilter {

    /** After the token check (it gives the user id), before the body limit. */
    static final int ORDER = JwtFilter.ORDER + 25;
    static final String METRIC = "gateway.rate_limited";
    static final String LIMIT_HEADER = "RateLimit-Limit";
    static final String REMAINING_HEADER = "RateLimit-Remaining";
    /** The sampled log remembers this many buckets at most, then starts again. */
    static final int LOGGED_KEYS = 10_000;

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    private final RouteTable routes;
    private final RateLimitSettings settings;
    private final RedisRateLimiter limiter;
    private final GatewayErrors errors;
    private final ApplicationContext apiContext;
    private final MeterRegistry meters;
    private final Clock clock;
    private final Map<String, Long> lastLogged = new ConcurrentHashMap<>();

    @Autowired
    public RateLimitFilter(RouteTable routes, RateLimitSettings settings, RedisRateLimiter limiter,
            GatewayErrors errors, ApplicationContext apiContext, MeterRegistry meters) {
        this(routes, settings, limiter, errors, apiContext, meters, Clock.systemUTC());
    }

    RateLimitFilter(RouteTable routes, RateLimitSettings settings, RedisRateLimiter limiter, GatewayErrors errors,
            ApplicationContext apiContext, MeterRegistry meters, Clock clock) {
        this.routes = routes;
        this.settings = settings;
        this.limiter = limiter;
        this.errors = errors;
        this.apiContext = apiContext;
        this.meters = meters;
        this.clock = clock;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (exchange.getApplicationContext() != apiContext) {
            return chain.filter(exchange);   // the management server
        }
        String path = exchange.getRequest().getPath().value();
        RouteTable.Match match = routes.match(path, exchange.getRequest().getMethod().name());
        if (!match.found() || match.route().limits().isEmpty()) {
            return chain.filter(exchange);
        }
        RouteTable.Route route = match.route();
        List<RouteTable.Limit> limits = route.limits();
        List<Bucket> buckets = buckets(route, path, exchange);
        long now = clock.millis();
        return limiter.check(buckets, now)
                .map(Optional::of)
                .onErrorResume(e -> {
                    log.atWarn().addKeyValue("event", "gateway.rate_limit_unavailable")
                            .addKeyValue("routeId", route.id()).addKeyValue("error", e.getClass().getSimpleName())
                            .log("gateway.rate_limit_unavailable");
                    return Mono.just(Optional.empty());   // step 4: the in-memory limiter decides
                })
                .flatMap(decision -> decision.isEmpty() ? chain.filter(exchange)
                        : reply(exchange, chain, route, limits, buckets, decision.get(), now));
    }

    private Mono<Void> reply(ServerWebExchange exchange, WebFilterChain chain, RouteTable.Route route,
            List<RouteTable.Limit> limits, List<Bucket> buckets, Decision decision, long now) {
        HttpHeaders headers = exchange.getResponse().getHeaders();
        headers.set(LIMIT_HEADER, Integer.toString(decision.limit()));
        headers.set(REMAINING_HEADER, Long.toString(decision.remaining()));
        if (decision.allowed()) {
            return chain.filter(exchange);
        }
        String bucket = limits.get(decision.bucket()).bucket();
        Counter.builder(METRIC).description("Requests the gateway's rate limits refused (429)")
                .tag("routeId", route.id()).tag("bucket", bucket).register(meters).increment();
        logRefusal(exchange, route, bucket, buckets.get(decision.bucket()), now);
        headers.set(HttpHeaders.RETRY_AFTER, Long.toString(decision.retryAfterSec()));
        return errors.write(exchange, ErrorCode.RATE_LIMITED, Map.of("retryAfterSec", decision.retryAfterSec()));
    }

    /** The request's buckets, in the route's order: bucket names hold the subject, never a number. */
    List<Bucket> buckets(RouteTable.Route route, String path, ServerWebExchange exchange) {
        List<Bucket> buckets = new ArrayList<>();
        for (RouteTable.Limit limit : route.limits()) {
            String name = switch (limit.bucket()) {
                case "ip" -> "ip:" + ipKey(exchange);
                case "user" -> "u:" + user(exchange);
                case "op" -> "op:" + route.id() + ":" + subject(limit.subject(), route, path, exchange);
                default -> throw new IllegalStateException(
                        "route " + route.id() + ": unknown bucket " + limit.bucket());
            };
            buckets.add(new Bucket(name, settings.limit(limit.setting())));
        }
        return buckets;
    }

    /** ip, user, user:{param} or {param}, with the parameter's value from the request path. */
    static String subject(String subject, RouteTable.Route route, String path, ServerWebExchange exchange) {
        if ("ip".equals(subject)) {
            return ipKey(exchange);
        }
        String user = subject.startsWith("user") ? user(exchange) : null;
        String rest = user == null ? subject : subject.substring("user".length());
        if (rest.startsWith(":")) {
            rest = rest.substring(1);
        }
        String value = rest.isEmpty() ? null : parameter(route.path(), path, rest);
        if (user == null) {
            return value;
        }
        return value == null ? user : user + ":" + value;
    }

    /** The value of {name} in the path: the segment in the same place as in the route's template. */
    static String parameter(String template, String path, String placeholder) {
        String[] names = template.split("/", -1);
        String[] values = path.split("/", -1);
        for (int i = 0; i < names.length && i < values.length; i++) {
            if (names[i].equals(placeholder)) {
                return values[i];
            }
        }
        throw new IllegalStateException("route " + template + " has no " + placeholder);
    }

    private static String ipKey(ServerWebExchange exchange) {
        return RateLimits.ipKey(exchange.getAttribute(ForwardedHeadersFilter.CLIENT_IP));
    }

    private static String user(ServerWebExchange exchange) {
        return JwtFilter.identity(exchange).map(Accepted::userId).map(Object::toString)
                .orElseThrow(() -> new IllegalStateException("a user bucket on a request without a checked token"));
    }

    /** At most one log per bucket per minute (a flood of 429s is one line a minute). */
    private void logRefusal(ServerWebExchange exchange, RouteTable.Route route, String bucket, Bucket counted,
            long now) {
        Long minute = SlidingWindow.minute(now);
        if (minute.equals(lastLogged.put(counted.name(), minute))) {
            return;
        }
        if (lastLogged.size() > LOGGED_KEYS) {
            lastLogged.clear();
        }
        var line = log.atInfo().addKeyValue("event", "gateway.rate_limited").addKeyValue("routeId", route.id())
                .addKeyValue("bucket", bucket).addKeyValue("requestId", RequestIdFilter.of(exchange));
        Optional<Accepted> identity = JwtFilter.identity(exchange);
        if (identity.isPresent()) {
            line = line.addKeyValue("userId", identity.get().userId());
        } else {
            String ip = exchange.getAttribute(ForwardedHeadersFilter.CLIENT_IP);
            line = line.addKeyValue("clientIpHash", ip == null ? null : AccessLogFilter.hash(ip));
        }
        line.log("gateway.rate_limited");
    }
}
