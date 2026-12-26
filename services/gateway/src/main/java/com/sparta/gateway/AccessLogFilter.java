package com.sparta.gateway;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

/**
 * One access log line per request (GW-01 step 8; event gateway.access, INFO), written when the reply starts:
 * request_id, method, routeId, path (never the query), status, durationMs, user_id (once GW-02 knows it) and
 * clientIpHash. Never written: Authorization, X-Upload-Token, cookies, bodies, query strings, the IP itself.
 *
 * <p>clientIpHash is the first 32 hex characters of SHA-256 of the client IP, the same as the ip:&lt;hash&gt; of
 * CON-04's idempotency owner, so the two can be matched. A request the client gave up on before any reply is logged
 * with status 499.
 */
@Component
@Order(AccessLogFilter.ORDER)
public class AccessLogFilter implements WebFilter {

    static final int ORDER = RequestIdFilter.ORDER + 2;
    static final String EVENT = "gateway.access";
    /** Set by the JWT check (GW-02) to the caller's user id. */
    public static final String USER_ID = AccessLogFilter.class.getName() + ".userId";
    static final int CLIENT_GONE = 499;

    private static final Logger LOG = LoggerFactory.getLogger(AccessLogFilter.class);

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        long start = System.nanoTime();
        AtomicBoolean logged = new AtomicBoolean();
        exchange.getResponse().beforeCommit(() -> {
            HttpStatusCode status = exchange.getResponse().getStatusCode();
            log(exchange, start, status == null ? 200 : status.value(), logged);
            return Mono.empty();
        });
        return chain.filter(exchange).doFinally(signal -> {
            if (signal == SignalType.CANCEL) {
                log(exchange, start, CLIENT_GONE, logged);
            }
        });
    }

    private static void log(ServerWebExchange exchange, long start, int status, AtomicBoolean logged) {
        if (!logged.compareAndSet(false, true)) {
            return;
        }
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        String clientIp = exchange.getAttribute(ForwardedHeadersFilter.CLIENT_IP);
        String userId = exchange.getAttribute(USER_ID);
        LoggingEventBuilder line = LOG.atInfo()
                .addKeyValue("event", EVENT)
                .addKeyValue("request_id", RequestIdFilter.of(exchange))
                .addKeyValue("method", exchange.getRequest().getMethod().name())
                .addKeyValue("routeId", route == null ? null : route.getId())
                .addKeyValue("path", exchange.getRequest().getPath().value())
                .addKeyValue("status", status)
                .addKeyValue("durationMs", (System.nanoTime() - start) / 1_000_000)
                .addKeyValue("clientIpHash", clientIp == null ? null : hash(clientIp));
        if (userId != null) {
            line = line.addKeyValue("user_id", userId);
        }
        line.log(EVENT);
    }

    /** The first 32 hex characters of SHA-256 (as CON-04's ip:&lt;hash&gt;). */
    static String hash(String clientIp) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(clientIp.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 32);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every JVM has SHA-256", e);
        }
    }
}
