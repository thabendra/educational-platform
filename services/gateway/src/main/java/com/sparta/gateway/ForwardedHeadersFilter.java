package com.sparta.gateway;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import reactor.core.publisher.Mono;

/**
 * After the request id (GW-01 step 2): the client IP, then the identity headers.
 *
 * <p>Client IP: X-Forwarded-For is trusted only for the hops our own proxies add (sparta.gateway.trusted-proxy-hops,
 * 1: the ALB or ingress-nginx appends the address it saw). The client IP is the address that many places from the
 * right; with no usable header it is the connection's address. The service gets X-Forwarded-For with that single
 * address, and GW-03's per-IP limits read it from {@link #CLIENT_IP}.
 *
 * <p>Web server calls (CR-27): the web server calls from inside the cluster, past the ALB, with X-Sparta-Web-Key.
 * When that key equals sparta.gateway.web-server.key (constant-time compare), the client IP is the last address the
 * web server put in X-Forwarded-For. A missing key changes nothing; a wrong one is ignored too and logged as
 * gateway.web_key_invalid.
 *
 * <p>Identity: X-User-Id, X-Role and X-Token-Exp from a client are always removed (AC-6); only GW-02 sets them, from
 * a JWT it checked. X-Sparta-Web-Key is removed too, so it never reaches a service (CR-27).
 *
 * <p>Spring Cloud Gateway removes every X-Forwarded-* header when it proxies (no trusted proxies are configured, on
 * purpose: this filter decides what to trust). {@link ToService} then sets the one client address again.
 */
@Component
@Order(ForwardedHeadersFilter.ORDER)
public class ForwardedHeadersFilter implements WebFilter {

    static final int ORDER = RequestIdFilter.ORDER + 10;
    public static final String CLIENT_IP = ForwardedHeadersFilter.class.getName() + ".clientIp";
    static final String FORWARDED_FOR = "X-Forwarded-For";
    static final String WEB_KEY = "X-Sparta-Web-Key";
    static final List<String> REMOVED = List.of("X-User-Id", "X-Role", "X-Token-Exp", WEB_KEY);

    private static final Logger LOG = LoggerFactory.getLogger(ForwardedHeadersFilter.class);

    private final int trustedHops;
    private final byte[] webKey;

    public ForwardedHeadersFilter(GatewayProperties properties) {
        this.trustedHops = properties.trustedProxyHops();
        this.webKey = properties.webServer().hasKey() ? properties.webServer().key().getBytes(StandardCharsets.UTF_8)
                : null;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
        String connection = remote == null || remote.getAddress() == null ? null : remote.getAddress().getHostAddress();
        HttpHeaders headers = exchange.getRequest().getHeaders();
        int hops = fromWebServer(headers.getFirst(WEB_KEY)) ? 1 : trustedHops;
        String clientIp = clientIp(headers.getValuesAsList(FORWARDED_FOR), connection, hops);
        if (clientIp != null) {
            exchange.getAttributes().put(CLIENT_IP, clientIp);
        }
        return chain.filter(exchange.mutate().request(r -> r.headers(h -> clean(h, clientIp))).build());
    }

    /** True only for the right key; a wrong one is logged (without its value). */
    boolean fromWebServer(String sent) {
        if (sent == null) {
            return false;
        }
        if (webKey != null && MessageDigest.isEqual(webKey, sent.getBytes(StandardCharsets.UTF_8))) {
            return true;
        }
        LOG.warn("gateway.web_key_invalid: a request carried a wrong X-Sparta-Web-Key; it was ignored");
        return false;
    }

    static void clean(HttpHeaders headers, String clientIp) {
        REMOVED.forEach(headers::remove);
        headers.remove(FORWARDED_FOR);
        headers.remove("Forwarded");
        if (clientIp != null) {
            headers.set(FORWARDED_FOR, clientIp);
        }
    }

    /**
     * The address {@code hops} places from the right of X-Forwarded-For (all its header lines, in order); the left-most
     * when the chain is shorter (every entry then came from a trusted proxy). The connection's address when hops is 0,
     * the header is missing, or the chosen entry is not an IP address.
     */
    static String clientIp(List<String> forwardedFor, String connection, int hops) {
        List<String> chain = new ArrayList<>();
        for (String line : forwardedFor) {
            for (String entry : line.split(",")) {
                if (!entry.isBlank()) {
                    chain.add(entry.strip());
                }
            }
        }
        if (hops <= 0 || chain.isEmpty()) {
            return connection;
        }
        String chosen = chain.get(Math.max(0, chain.size() - hops));
        return isIp(chosen) ? chosen : connection;
    }

    /**
     * The last header filter of the proxied request: X-Forwarded-For is the client IP alone, and the identity
     * headers are only those of a token GW-02 checked ({@link JwtFilter#IDENTITY}), set after the client's are gone.
     */
    @Component
    static class ToService implements HttpHeadersFilter, Ordered {

        @Override
        public HttpHeaders filter(HttpHeaders input, ServerWebExchange exchange) {
            String clientIp = exchange.getAttribute(CLIENT_IP);
            HttpHeaders headers = new HttpHeaders();
            headers.putAll(input);
            clean(headers, clientIp);
            JwtFilter.identity(exchange).ifPresent(identity -> {
                headers.set("X-User-Id", identity.userId().toString());
                headers.set("X-Role", identity.role());
                headers.set("X-Token-Exp", Long.toString(identity.exp()));
            });
            return headers;
        }

        @Override
        public int getOrder() {
            return Ordered.LOWEST_PRECEDENCE;   // after Spring Cloud Gateway's own (RemoveXForwardedHeadersFilter: 0)
        }
    }

    static boolean isIp(String text) {
        try {
            InetAddress.ofLiteral(text);   // a literal only: never a DNS lookup
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
