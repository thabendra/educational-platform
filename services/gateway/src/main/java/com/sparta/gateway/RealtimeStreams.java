package com.sparta.gateway;

import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.socket.CloseStatus;
import org.springframework.web.reactive.socket.WebSocketSession;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * The gateway's long connections (GW-04): the open chat sockets and notification streams of this pod.
 * <ul>
 *   <li>gateway_open_websockets and gateway_open_sse (gauges); gateway_stream_closed_total{route, reason} with
 *       reason client (the browser left), upstream (Chat or Notification ended it) or shutdown (this pod stops).</li>
 *   <li>logs gateway.stream_opened (DEBUG: route, requestId, userId for SSE) and gateway.stream_closed (INFO: route,
 *       requestId, durationSec, reason). Never a frame, an event or a token.</li>
 *   <li>Shutdown (a rolling update, after the preStop wait): the pod takes no new socket or stream (503
 *       SERVICE_UNAVAILABLE), closes its sockets with 1001 (going away) and ends its streams. The browsers reconnect
 *       through another pod and catch up (since, Last-Event-ID). It stops before the web server's graceful shutdown,
 *       which then has no long connection left to wait for.</li>
 * </ul>
 */
@Component
public class RealtimeStreams implements SmartLifecycle {

    static final String OPEN_WEBSOCKETS = "gateway.open.websockets";
    static final String OPEN_SSE = "gateway.open.sse";
    static final String CLOSED = "gateway.stream.closed";

    /** Why a connection ended; the counter's reason tag. The first one known wins. */
    enum Reason {
        CLIENT, UPSTREAM, SHUTDOWN;

        String tag() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(RealtimeStreams.class);

    private final MeterRegistry meters;
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final Set<Stream> streams = ConcurrentHashMap.newKeySet();
    private volatile boolean accepting = true;
    private volatile boolean running;

    public RealtimeStreams(MeterRegistry meters) {
        this.meters = meters;
        Gauge.builder(OPEN_WEBSOCKETS, sockets, Set::size).description("Chat sockets open through this gateway pod")
                .register(meters);
        Gauge.builder(OPEN_SSE, streams, Set::size).description("Notification streams open through this gateway pod")
                .register(meters);
    }

    /** False once the pod shuts down: new sockets and streams are refused with 503. */
    public boolean accepting() {
        return accepting;
    }

    /** A chat socket the browser opened; {@link Socket#closed()} when it ends. */
    Socket socketOpened(String route, String requestId, WebSocketSession browser) {
        Socket socket = new Socket(route, requestId, browser);
        sockets.add(socket);
        if (!accepting) {   // shutdown started while this one was being upgraded
            socket.goAway();
        }
        opened(route, requestId, null);
        return socket;
    }

    /** A notification stream that started to flow; {@link Stream#closed(Reason)} when it ends. */
    Stream streamOpened(String route, String requestId, UUID userId) {
        Stream stream = new Stream(route, requestId);
        streams.add(stream);
        if (!accepting) {
            stream.end();
        }
        opened(route, requestId, userId);
        return stream;
    }

    private static void opened(String route, String requestId, UUID userId) {
        var line = log.atDebug().addKeyValue("event", "gateway.stream_opened").addKeyValue("route", route)
                .addKeyValue("requestId", requestId);
        if (userId != null) {
            line = line.addKeyValue("userId", userId);
        }
        line.log("gateway.stream_opened");
    }

    private void closed(String route, String requestId, long startNanos, Reason reason) {
        Counter.builder(CLOSED).description("Long connections (chat sockets, notification streams) that ended")
                .tag("route", route).tag("reason", reason.tag()).register(meters).increment();
        log.atInfo().addKeyValue("event", "gateway.stream_closed").addKeyValue("route", route)
                .addKeyValue("requestId", requestId)
                .addKeyValue("durationSec", Duration.ofNanos(System.nanoTime() - startNanos).toSeconds())
                .addKeyValue("reason", reason.tag()).log("gateway.stream_closed");
    }

    /** One chat socket: the browser's session and, once connected, Chat's. */
    final class Socket {

        private final String route;
        private final String requestId;
        private final WebSocketSession browser;
        private final long start = System.nanoTime();
        private final AtomicReference<Reason> reason = new AtomicReference<>();
        private volatile WebSocketSession chat;
        private volatile boolean done;

        private Socket(String route, String requestId, WebSocketSession browser) {
            this.route = route;
            this.requestId = requestId;
            this.browser = browser;
        }

        void connected(WebSocketSession chatSession) {
            this.chat = chatSession;
            if (!accepting) {
                goAway();
            }
        }

        /** Remembers who ended the socket; only the first call counts. */
        void endedBy(Reason by) {
            reason.compareAndSet(null, by);
        }

        /** 1001 to both sides: this pod is going away (shutdown). */
        void goAway() {
            endedBy(Reason.SHUTDOWN);
            browser.close(CloseStatus.GOING_AWAY).subscribe();
            WebSocketSession c = chat;
            if (c != null) {
                c.close(CloseStatus.GOING_AWAY).subscribe();
            }
        }

        /** Both sides are done: counted once. */
        void closed() {
            if (done) {
                return;
            }
            done = true;
            sockets.remove(this);
            Reason by = reason.get();
            RealtimeStreams.this.closed(route, requestId, start, by == null ? Reason.UPSTREAM : by);
        }
    }

    /** One notification stream: {@link #ended()} signals when the gateway ends it. */
    final class Stream {

        private final String route;
        private final String requestId;
        private final long start = System.nanoTime();
        private final Sinks.One<Boolean> end = Sinks.one();
        private volatile boolean shutdown;
        private volatile boolean done;

        private Stream(String route, String requestId) {
            this.route = route;
            this.requestId = requestId;
        }

        /** Emits once the gateway ends the stream (shutdown). */
        Mono<Boolean> ended() {
            return end.asMono();
        }

        boolean endedByShutdown() {
            return shutdown;
        }

        void end() {
            shutdown = true;
            end.tryEmitValue(true);
        }

        void closed(Reason reason) {
            if (done) {
                return;
            }
            done = true;
            streams.remove(this);
            RealtimeStreams.this.closed(route, requestId, start, shutdown ? Reason.SHUTDOWN : reason);
        }
    }

    @Override
    public void start() {
        accepting = true;
        running = true;
    }

    /** Before the web server's graceful shutdown (it stops at a lower phase): no new ones, then end the open ones. */
    @Override
    public void stop() {
        accepting = false;
        sockets.forEach(Socket::goAway);
        streams.forEach(Stream::end);
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return SmartLifecycle.DEFAULT_PHASE;
    }
}
