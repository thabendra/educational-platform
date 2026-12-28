package com.sparta.gateway;

import java.util.UUID;

import org.reactivestreams.Publisher;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.sparta.gateway.RealtimeStreams.Reason;
import com.sparta.gateway.RealtimeStreams.Stream;
import com.sparta.gateway.TokenChecker.Accepted;
import com.sparta.platform.core.error.ErrorCode;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

/**
 * The notification stream's life at the gateway (GW-04), on the sse routes of the route table, after the JWT check
 * and the limits:
 * <ul>
 *   <li>a reply that is an event stream (text/event-stream) is counted and logged by {@link RealtimeStreams} while
 *       it flows: ended by the browser (client), by Notification (upstream, e.g. at X-Token-Exp) or by this pod
 *       (shutdown). Any other reply (an error) is not a stream.</li>
 *   <li>on shutdown the gateway ends the stream cleanly; the browser reopens it with Last-Event-ID through another
 *       pod. A new stream then gets 503 SERVICE_UNAVAILABLE.</li>
 * </ul>
 * The events pass as they come: Spring Cloud Gateway flushes each one (text/event-stream is a streaming type).
 */
@Component
@Order(EventStreamFilter.ORDER)
public class EventStreamFilter implements WebFilter {

    /** After the limits: a refused stream is never counted. */
    static final int ORDER = RateLimitFilter.ORDER + 5;
    static final String SSE = "sse";

    private final RouteTable routes;
    private final RealtimeStreams streams;
    private final GatewayErrors errors;

    public EventStreamFilter(RouteTable routes, RealtimeStreams streams, GatewayErrors errors) {
        this.routes = routes;
        this.streams = streams;
        this.errors = errors;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        RouteTable.Match match = routes.match(exchange.getRequest().getPath().value(),
                exchange.getRequest().getMethod().name());
        if (!match.found() || !SSE.equals(match.route().kind())) {
            return chain.filter(exchange);
        }
        if (!streams.accepting()) {
            return errors.write(exchange, ErrorCode.SERVICE_UNAVAILABLE);
        }
        UUID userId = JwtFilter.identity(exchange).map(Accepted::userId).orElse(null);
        Counted response = new Counted(exchange.getResponse(), match.route().id(), RequestIdFilter.of(exchange), userId);
        return chain.filter(exchange.mutate().response(response).build());
    }

    /** The reply, whose body is counted as a stream when it is one, and ended on shutdown. */
    final class Counted extends ServerHttpResponseDecorator {

        private final String route;
        private final String requestId;
        private final UUID userId;

        Counted(ServerHttpResponse delegate, String route, String requestId, UUID userId) {
            super(delegate);
            this.route = route;
            this.requestId = requestId;
            this.userId = userId;
        }

        @Override
        public Mono<Void> writeWith(Publisher<? extends DataBuffer> body) {
            return super.writeWith(counted(Flux.from(body)));
        }

        @Override
        public Mono<Void> writeAndFlushWith(Publisher<? extends Publisher<? extends DataBuffer>> body) {
            return super.writeAndFlushWith(counted(Flux.from(body)));
        }

        private <T> Flux<T> counted(Flux<T> body) {
            return Flux.defer(() -> {
                if (!ReplyHeadersFilter.isEventStream(getHeaders())) {
                    return body;
                }
                Stream stream = streams.streamOpened(route, requestId, userId);
                return body.takeUntilOther(stream.ended())
                        .doFinally(signal -> stream.closed(signal == SignalType.CANCEL ? Reason.CLIENT : Reason.UPSTREAM));
            });
        }
    }
}
