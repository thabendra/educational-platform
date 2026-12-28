package com.sparta.gateway;

import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.isAlreadyRouted;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.setAlreadyRouted;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.filter.WebsocketRoutingFilter;
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.reactive.socket.CloseStatus;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.springframework.web.reactive.socket.client.WebSocketClient;
import org.springframework.web.reactive.socket.server.WebSocketService;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.util.UriComponentsBuilder;

import com.sparta.gateway.RealtimeStreams.Reason;
import com.sparta.gateway.RealtimeStreams.Socket;
import com.sparta.platform.core.error.ErrorCode;

import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * The chat socket's proxy (GW-04): a WebSocket upgrade on a websocket route of the route table goes here, not to
 * Spring Cloud Gateway's {@link WebsocketRoutingFilter} (it runs just before it and marks the request routed). It
 * uses that filter's parts (the upgrade, with the 64 KB frame limit; the WebSocket client; the header filters) and
 * adds what GW-04 needs:
 * <ul>
 *   <li>Chat first: the gateway connects to Chat, then upgrades the browser. Chat with no ready pod is 503
 *       SERVICE_UNAVAILABLE before any upgrade, as for any other route (GatewayErrors).</li>
 *   <li>Close codes pass through as they are, 1012 (Chat restarting) and 1013 too: Spring Cloud Gateway's proxy
 *       turns those into 1002. Only codes that may never be sent go another way: none (1005) is 1000, a lost
 *       connection (1006) and the rest are 1011.</li>
 *   <li>Counted and logged by {@link RealtimeStreams}; on shutdown both sides get 1001 and a new upgrade gets 503.</li>
 * </ul>
 * The Origin header goes on to Chat, which checks it (1008); there is no token here (Chat reads the first message).
 */
@Component
public class ChatSocketProxy implements GlobalFilter, Ordered {

    static final String WEBSOCKET = "websocket";
    /** Sec-WebSocket-* belong to each handshake, the browser's and Chat's; the client writes its own. */
    static final String HANDSHAKE_PREFIX = "sec-websocket";
    /** How long Chat's side waits for the browser's side once the browser's handshake is answered. */
    static final Duration HANDSHAKE_WAIT = Duration.ofSeconds(10);

    private final Set<String> socketRoutes;
    private final WebSocketService upgrades;
    private final WebSocketClient client;
    private final ObjectProvider<List<HttpHeadersFilter>> headersFilters;
    private final RealtimeStreams streams;
    private final GatewayErrors errors;

    public ChatSocketProxy(RouteTable routes, WebSocketService upgrades, WebSocketClient client,
            ObjectProvider<List<HttpHeadersFilter>> headersFilters, RealtimeStreams streams, GatewayErrors errors) {
        this.socketRoutes = routes.routes().stream().filter(r -> WEBSOCKET.equals(r.kind())).map(RouteTable.Route::id)
                .collect(Collectors.toUnmodifiableSet());
        this.upgrades = upgrades;
        this.client = client;
        this.headersFilters = headersFilters;
        this.streams = streams;
        this.errors = errors;
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE - 2;   // just before WebsocketRoutingFilter (LOWEST_PRECEDENCE - 1)
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        Route route = exchange.getAttribute(GATEWAY_ROUTE_ATTR);
        if (isAlreadyRouted(exchange) || route == null || !socketRoutes.contains(route.getId())
                || !WEBSOCKET.equalsIgnoreCase(exchange.getRequest().getHeaders().getUpgrade())) {
            return chain.filter(exchange);   // another route, or a plain GET (it goes to Chat as HTTP)
        }
        setAlreadyRouted(exchange);
        if (!streams.accepting()) {
            return errors.write(exchange, ErrorCode.SERVICE_UNAVAILABLE);
        }
        URI chat = socketUrl(exchange.getRequiredAttribute(GATEWAY_REQUEST_URL_ATTR));
        List<String> protocols = protocols(exchange.getRequest().getHeaders());
        String requestId = RequestIdFilter.of(exchange);
        return client.execute(chat, toChat(exchange), new WebSocketHandler() {

            @Override
            public List<String> getSubProtocols() {
                return protocols;
            }

            /**
             * Chat's side stays open until the relay is done: the browser's upgrade completes at the handshake, and
             * the client closes Chat's side when this returns. No relay within HANDSHAKE_WAIT (the browser's
             * handshake failed): Chat's side closes.
             */
            @Override
            public Mono<Void> handle(WebSocketSession chatSession) {
                String chosen = chatSession.getHandshakeInfo().getSubProtocol();
                Sinks.One<Boolean> started = Sinks.one();
                Sinks.Empty<Void> done = Sinks.empty();
                return upgrades.handleRequest(exchange, new WebSocketHandler() {

                    @Override
                    public List<String> getSubProtocols() {
                        return chosen == null ? List.of() : List.of(chosen);
                    }

                    @Override
                    public Mono<Void> handle(WebSocketSession browser) {
                        started.tryEmitValue(true);
                        return relay(streams.socketOpened(route.getId(), requestId, browser), browser, chatSession)
                                .doFinally(signal -> done.tryEmitEmpty());
                    }
                }).then(started.asMono().timeout(HANDSHAKE_WAIT, Mono.empty())).flatMap(relaying -> done.asMono());
            }
        });
    }

    /** Frames both ways until both sides are closed; a close on one side closes the other with the same code. */
    static Mono<Void> relay(Socket socket, WebSocketSession browser, WebSocketSession chat) {
        socket.connected(chat);
        Mono<Void> chatClosed = chat.closeStatus().defaultIfEmpty(CloseStatus.NO_CLOSE_FRAME)
                .doOnNext(status -> socket.endedBy(Reason.UPSTREAM)).filter(status -> browser.isOpen())
                .flatMap(status -> browser.close(relayable(status)));
        Mono<Void> browserClosed = browser.closeStatus().defaultIfEmpty(CloseStatus.NO_CLOSE_FRAME)
                .doOnNext(status -> socket.endedBy(Reason.CLIENT)).filter(status -> chat.isOpen())
                .flatMap(status -> chat.close(relayable(status)));
        Mono.when(chatClosed, browserClosed).subscribe();
        Mono<Void> toChat = chat.send(browser.receive().doOnNext(WebSocketMessage::retain));
        Mono<Void> toBrowser = browser.send(chat.receive().doOnNext(WebSocketMessage::retain));
        return Mono.zip(toChat, toBrowser).then().doFinally(signal -> socket.closed());
    }

    /** The close code to send on: as it came when it may be sent in a close frame (RFC 6455, IANA registry). */
    static CloseStatus relayable(CloseStatus status) {
        int code = status.getCode();
        if (code >= 1000 && code <= 1003 || code >= 1007 && code <= 1014 || code >= 3000 && code <= 4999) {
            return status;
        }
        return code == CloseStatus.NO_STATUS_CODE.getCode() ? CloseStatus.NORMAL : CloseStatus.SERVER_ERROR;
    }

    /** http://chat:8080/v1/chat/ws as ws://, https as wss://. */
    static URI socketUrl(URI target) {
        String scheme = "https".equalsIgnoreCase(target.getScheme()) ? "wss" : "ws";
        return UriComponentsBuilder.fromUri(target).scheme(scheme).build(true).toUri();
    }

    /** The browser's headers as Spring Cloud Gateway's filters pass them (no hop-by-hop), less Host and the handshake. */
    HttpHeaders toChat(ServerWebExchange exchange) {
        HttpHeaders filtered = HttpHeadersFilter.filterRequest(headersFilters.getIfAvailable(ArrayList::new), exchange);
        HttpHeaders headers = new HttpHeaders();
        filtered.headerSet().forEach(entry -> {
            String name = entry.getKey().toLowerCase(Locale.ROOT);
            if (!name.equals("host") && !name.startsWith(HANDSHAKE_PREFIX)) {
                headers.addAll(entry.getKey(), entry.getValue());
            }
        });
        return headers;
    }

    /** Sec-WebSocket-Protocol's values, one per protocol. */
    static List<String> protocols(HttpHeaders headers) {
        List<String> protocols = new ArrayList<>();
        for (String value : headers.getOrEmpty("Sec-WebSocket-Protocol")) {
            protocols.addAll(List.of(StringUtils.tokenizeToStringArray(value, ",")));
        }
        return protocols;
    }
}
