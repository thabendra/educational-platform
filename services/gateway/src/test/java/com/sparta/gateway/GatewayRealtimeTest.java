package com.sparta.gateway;

import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.reactive.socket.CloseStatus;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient;

import com.github.tomakehurst.wiremock.WireMockServer;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.netty.handler.codec.http.HttpHeaderNames;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;
import reactor.netty.http.server.WebsocketServerSpec;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * The chat socket and the notification stream through the gateway (GW-04 AC-1 to AC-6). Chat is a test echo
 * WebSocket server and Notification a test SSE server (Reactor Netty, in this JVM); Account's JWKS comes from a stub.
 *
 * <p>AC-1 and AC-2 say 10 minutes. In CI they hold the connections 70 s, longer than the common 60 s idle limits, so a
 * hidden time limit would show; GW04_HOLD_SEC=600 runs the full 10 minutes.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayRealtimeTest {

    static final Duration HOLD = Duration.ofSeconds(Long.parseLong(System.getenv().getOrDefault("GW04_HOLD_SEC", "70")));
    static final Duration PING_EVERY = Duration.ofSeconds(25);    // the browser's chat ping (CHT-08)
    static final Duration EVENT_EVERY = Duration.ofSeconds(30);   // AC-2
    static final String ORIGIN = "https://elsewhere.example";    // not an allowed origin: Chat decides, not the gateway
    static final JsonMapper JSON = JsonMapper.builder().build();

    static final WireMockServer ACCOUNT = new WireMockServer(wireMockConfig().dynamicPort());
    static final AtomicInteger UPGRADES = new AtomicInteger();
    static final AtomicReference<io.netty.handler.codec.http.HttpHeaders> UPGRADE_HEADERS = new AtomicReference<>();
    static final AtomicReference<io.netty.handler.codec.http.HttpHeaders> STREAM_HEADERS = new AtomicReference<>();
    static volatile int events = 1;

    /**
     * Chat: echoes every text frame, except "close N", on which it closes the socket with code N. Its own frame limit
     * is high, so a too-big frame is the gateway's to refuse.
     */
    static final DisposableServer CHAT = HttpServer.create().port(0).route(routes -> routes.get("/v1/chat/ws",
            (request, response) -> {
                UPGRADES.incrementAndGet();
                UPGRADE_HEADERS.set(request.requestHeaders());
                return response.sendWebsocket((in, out) -> in.aggregateFrames().receive().asString()
                        .concatMap(text -> text.startsWith("close ")
                                ? out.sendClose(Integer.parseInt(text.substring(6)), "test")
                                : out.sendString(Mono.just(text)).then())
                        .then(), WebsocketServerSpec.builder().maxFramePayloadLength(1 << 20).build());
            })).bindNow();

    /** Notification: `events` events, one every 30 s from the start, each with the time it was sent. */
    static final DisposableServer NOTIFICATION = HttpServer.create().port(0).route(routes -> routes.get(
            "/v1/notifications/stream", (request, response) -> {
                STREAM_HEADERS.set(request.requestHeaders());
                return response.header(HttpHeaderNames.CONTENT_TYPE, "text/event-stream")
                        .sendString(Flux.interval(Duration.ZERO, EVENT_EVERY).take(events)
                                .map(i -> "id: " + i + "\ndata: " + System.currentTimeMillis() + "\n\n"));
            })).bindNow();

    @DynamicPropertySource
    static void targets(DynamicPropertyRegistry registry) {
        ACCOUNT.start();
        for (String target : List.of("account", "video", "graphql")) {
            registry.add("sparta.gateway.targets." + target, () -> "http://localhost:" + ACCOUNT.port());
        }
        registry.add("sparta.gateway.targets.chat", () -> "http://localhost:" + CHAT.port());
        registry.add("sparta.gateway.targets.notification", () -> "http://localhost:" + NOTIFICATION.port());
    }

    @AfterAll
    static void stopServers() {
        ACCOUNT.stop();
        CHAT.disposeNow();
        NOTIFICATION.disposeNow();
    }

    @LocalServerPort
    int port;

    @Autowired
    JwksKeys keys;

    final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    final ReactorNettyWebSocketClient sockets = new ReactorNettyWebSocketClient();

    @BeforeEach
    void reset() {
        ACCOUNT.resetAll();
        TestTokens.serveKeys(ACCOUNT, keys);
        UPGRADE_HEADERS.set(null);
        STREAM_HEADERS.set(null);
        events = 1;
    }

    URI socket() {
        return URI.create("ws://localhost:" + port + "/v1/chat/ws");
    }

    HttpRequest.Builder stream(String query) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/notifications/stream" + query))
                .timeout(HOLD.plusSeconds(30)).header("Accept", "text/event-stream");
    }

    static HttpHeaders origin() {
        HttpHeaders headers = new HttpHeaders();
        headers.setOrigin(ORIGIN);
        return headers;
    }

    @Test
    void aSocketAndAStreamStayOpenAndEveryFrameAndEventGoesThroughAtOnce() throws Exception {   // AC-1, AC-2
        int pings = (int) (HOLD.toSeconds() / PING_EVERY.toSeconds()) + 1;     // 0 s, 25 s, 50 s … then one at HOLD
        Duration lastAfter = HOLD.minus(PING_EVERY.multipliedBy(pings - 1));
        events = (int) (HOLD.toSeconds() / EVENT_EVERY.toSeconds()) + 1;      // 0 s, 30 s, 60 s …
        List<String> echoes = new CopyOnWriteArrayList<>();
        Mono<Void> chat = sockets.execute(socket(), origin(), session -> {
            Flux<WebSocketMessage> frames = Flux.concat(
                    Flux.interval(Duration.ZERO, PING_EVERY).take(pings).map(i -> "ping " + i),
                    Mono.delay(lastAfter).thenReturn("last")).map(session::textMessage);
            Mono<Void> received = session.receive().map(WebSocketMessage::getPayloadAsText).doOnNext(echoes::add)
                    .take(pings + 1).then();
            return Mono.when(session.send(frames), received).then(session.close());
        });
        CompletableFuture<Void> socketDone = chat.toFuture();
        List<Long> delaysMs = new CopyOnWriteArrayList<>();

        HttpResponse<Stream<String>> reply = http.send(stream("").header("Authorization", TestTokens.bearer()).build(),
                HttpResponse.BodyHandlers.ofLines());
        try (Stream<String> lines = reply.body()) {
            lines.filter(line -> line.startsWith("data: "))
                    .forEach(line -> delaysMs.add(System.currentTimeMillis() - Long.parseLong(line.substring(6))));
        }
        socketDone.get(HOLD.toSeconds() + 30, java.util.concurrent.TimeUnit.SECONDS);

        assertThat(reply.statusCode()).isEqualTo(200);
        assertThat(delaysMs).hasSize(events).allSatisfy(ms -> assertThat(ms).isLessThan(1000));   // no buffering
        List<String> expected = new java.util.ArrayList<>();
        for (int i = 0; i < pings; i++) {
            expected.add("ping " + i);
        }
        expected.add("last");
        assertThat(echoes).containsExactlyElementsOf(expected);
    }

    @Test
    void aTokenInTheSocketsUrlIsRefusedBeforeTheUpgrade() throws Exception {   // AC-3
        int before = UPGRADES.get();

        RawReply reply = rawUpgrade(port, "/v1/chat/ws?token=abc");

        assertThat(reply.status()).isEqualTo(400);
        assertThat(error(reply.body())).containsEntry("code", "FIELD_INVALID").containsEntry("field", "token");
        assertThat(reply.headers()).doesNotContainKey("upgrade");
        assertThat(UPGRADES.get()).isEqualTo(before);
    }

    @Test
    void aQueryStringOnTheStreamIsRefusedEvenWithoutAToken() throws Exception {   // AC-3 (NFR-SE-18)
        HttpResponse<String> reply = http.send(stream("?token=abc").build(), HttpResponse.BodyHandlers.ofString());

        assertThat(reply.statusCode()).isEqualTo(400);
        assertThat(error(reply.body())).containsEntry("code", "FIELD_INVALID").containsEntry("field", "token");
        assertThat(STREAM_HEADERS.get()).isNull();
    }

    @Test
    void anUpgradeWithoutATokenReachesChatWithItsOrigin() {   // AC-4
        List<String> echoes = new CopyOnWriteArrayList<>();

        sockets.execute(socket(), origin(), session -> session.send(Mono.just(session.textMessage("hello")))
                .thenMany(session.receive().map(WebSocketMessage::getPayloadAsText).doOnNext(echoes::add).take(1))
                .then(session.close())).block(Duration.ofSeconds(10));

        assertThat(echoes).containsExactly("hello");
        assertThat(UPGRADE_HEADERS.get().get("Origin")).isEqualTo(ORIGIN);
        assertThat(UPGRADE_HEADERS.get().contains("Authorization")).isFalse();
        assertThat(UPGRADE_HEADERS.get().get("X-Request-Id")).isNotBlank();
    }

    @Test
    void framesUpTo64KbGoThroughAndABiggerOneIsClosedWith1009() {   // the gateway's frame limit
        String big = "x".repeat(60 * 1024);
        AtomicReference<String> echo = new AtomicReference<>();
        sockets.execute(socket(), origin(), session -> session.send(Mono.just(session.textMessage(big)))
                .thenMany(session.receive().map(WebSocketMessage::getPayloadAsText).doOnNext(echo::set).take(1))
                .then(session.close())).block(Duration.ofSeconds(10));
        assertThat(echo.get()).isEqualTo(big);

        AtomicReference<CloseStatus> closed = new AtomicReference<>();
        sockets.execute(socket(), origin(), session -> session.send(Mono.just(session.textMessage("x".repeat(70 * 1024))))
                .then(session.closeStatus().doOnNext(closed::set)).then()).block(Duration.ofSeconds(10));
        assertThat(closed.get().getCode()).isEqualTo(1009);
    }

    @Test
    void theStreamWithoutATokenIsUnauthenticatedBeforeAnyStreaming() throws Exception {   // AC-5
        HttpResponse<String> reply = http.send(stream("").build(), HttpResponse.BodyHandlers.ofString());

        assertThat(reply.statusCode()).isEqualTo(401);
        assertThat(error(reply.body())).containsEntry("code", "UNAUTHENTICATED");
        assertThat(STREAM_HEADERS.get()).isNull();
    }

    @Test
    void theStreamGetsTheIdentityAndTheLastEventIdAndIsNeitherBufferedNorCompressed() throws Exception {   // AC-6
        HttpResponse<String> reply = http.send(stream("").header("Authorization", TestTokens.bearer())
                .header("Last-Event-ID", "41").header("Accept-Encoding", "gzip").build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(reply.statusCode()).isEqualTo(200);
        assertThat(reply.body()).startsWith("id: 0\ndata: ");
        io.netty.handler.codec.http.HttpHeaders seen = STREAM_HEADERS.get();
        assertThat(seen.get("X-User-Id")).isEqualTo(TestTokens.USER.toString());
        assertThat(seen.get("X-Role")).isEqualTo("CUSTOMER");
        assertThat(Long.parseLong(seen.get("X-Token-Exp"))).isGreaterThan(System.currentTimeMillis() / 1000);
        assertThat(seen.get("Last-Event-ID")).isEqualTo("41");
        assertThat(reply.headers().firstValue("X-Accel-Buffering")).hasValue("no");
        assertThat(reply.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(reply.headers().firstValue("Content-Encoding")).isEmpty();
    }

    // ── Step 2: close codes, counting, shutdown ─────────────────────────────────────────────────────────────────

    @Autowired
    MeterRegistry meters;

    @Autowired
    RealtimeStreams streams;

    double closed(String route, String reason) {
        Counter counter = meters.find(RealtimeStreams.CLOSED).tags("route", route, "reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    double open(String gauge) {
        return meters.find(gauge).gauge().value();
    }

    static void await(String what, java.util.function.BooleanSupplier condition) throws InterruptedException {
        long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as(what).isLessThan(until);
            Thread.sleep(20);
        }
    }

    /** The close status the browser gets after it asked the test Chat to close with code. */
    CloseStatus closedByChatWith(int code) {
        AtomicReference<CloseStatus> status = new AtomicReference<>();
        sockets.execute(socket(), origin(), session -> session.send(Mono.just(session.textMessage("close " + code)))
                .then(session.closeStatus().doOnNext(status::set)).then()).block(Duration.ofSeconds(10));
        return status.get();
    }

    @Test
    void chatsCloseCodesReachTheBrowserAsTheyAre() {   // 1012 too: Chat restarting (CHT, §9.2)
        for (int code : new int[] {1000, 1008, 1011, 1012, 1013, 4001, 4029}) {
            assertThat(closedByChatWith(code).getCode()).as("close %d", code).isEqualTo(code);
        }
    }

    @Test
    void aSocketIsCountedWhileOpenAndByWhoEndedIt() throws Exception {   // observability
        await("the sockets of other tests are gone", () -> open(RealtimeStreams.OPEN_WEBSOCKETS) == 0);
        double byClient = closed("chat.socket", "client");
        double byChat = closed("chat.socket", "upstream");
        AtomicReference<Double> whileOpen = new AtomicReference<>();

        sockets.execute(socket(), origin(), session -> session.send(Mono.just(session.textMessage("hello")))
                .thenMany(session.receive().take(1))
                .then(Mono.fromRunnable(() -> whileOpen.set(open(RealtimeStreams.OPEN_WEBSOCKETS))))
                .then(session.close())).block(Duration.ofSeconds(10));
        await("closed by the client", () -> closed("chat.socket", "client") == byClient + 1);
        closedByChatWith(1000);
        await("closed by Chat", () -> closed("chat.socket", "upstream") == byChat + 1);

        assertThat(whileOpen.get()).isEqualTo(1);
        assertThat(open(RealtimeStreams.OPEN_WEBSOCKETS)).isZero();
    }

    @Test
    void aStreamIsCountedWhileItFlowsAndByWhoEndedIt() throws Exception {   // observability
        await("the streams of other tests are gone", () -> open(RealtimeStreams.OPEN_SSE) == 0);
        double byNotification = closed("notification.stream", "upstream");
        double byClient = closed("notification.stream", "client");

        http.send(stream("").header("Authorization", TestTokens.bearer()).build(), HttpResponse.BodyHandlers.ofString());
        await("ended by Notification", () -> closed("notification.stream", "upstream") == byNotification + 1);

        events = 1000;   // one every 30 s: the browser leaves first
        HttpResponse<InputStream> open = http.send(stream("").header("Authorization", TestTokens.bearer()).build(),
                HttpResponse.BodyHandlers.ofInputStream());
        assertThat(open.body().read()).isPositive();   // the first event came
        assertThat(open(RealtimeStreams.OPEN_SSE)).isEqualTo(1);
        open.body().close();
        await("ended by the browser", () -> closed("notification.stream", "client") == byClient + 1);
        assertThat(open(RealtimeStreams.OPEN_SSE)).isZero();
    }

    @Test
    void onShutdownSocketsGet1001StreamsEndAndNewOnesAreRefused() throws Exception {   // AC-7 (rolling update), in CI
        await("the sockets and streams of other tests are gone",
                () -> open(RealtimeStreams.OPEN_WEBSOCKETS) == 0 && open(RealtimeStreams.OPEN_SSE) == 0);
        double byShutdown = closed("chat.socket", "shutdown") + closed("notification.stream", "shutdown");
        events = 1000;
        AtomicReference<CloseStatus> status = new AtomicReference<>();
        CompletableFuture<Void> socketDone = sockets.execute(socket(), origin(),
                session -> session.closeStatus().doOnNext(status::set).then()).toFuture();
        HttpResponse<InputStream> stream = http.send(stream("").header("Authorization", TestTokens.bearer()).build(),
                HttpResponse.BodyHandlers.ofInputStream());
        await("both open", () -> open(RealtimeStreams.OPEN_WEBSOCKETS) == 1 && open(RealtimeStreams.OPEN_SSE) == 1);

        streams.stop();   // what Spring calls when the pod stops, before the web server's graceful shutdown
        try {
            socketDone.get(10, java.util.concurrent.TimeUnit.SECONDS);
            String rest = new String(stream.body().readAllBytes(), StandardCharsets.UTF_8);   // ends, not cut
            RawReply upgrade = rawUpgrade(port, "/v1/chat/ws");
            HttpResponse<String> again = http.send(stream("").header("Authorization", TestTokens.bearer()).build(),
                    HttpResponse.BodyHandlers.ofString());

            assertThat(status.get().getCode()).isEqualTo(1001);
            assertThat(rest).startsWith("id: 0\ndata: ").doesNotContain("id: 1");
            await("counted as shutdown", () -> closed("chat.socket", "shutdown")
                    + closed("notification.stream", "shutdown") == byShutdown + 2);
            assertThat(upgrade.status()).isEqualTo(503);
            assertThat(error(upgrade.body())).containsEntry("code", "SERVICE_UNAVAILABLE");
            assertThat(again.statusCode()).isEqualTo(503);
            assertThat(error(again.body())).containsEntry("code", "SERVICE_UNAVAILABLE");
        } finally {
            streams.start();
        }
    }

    @Test
    void theLongConnectionsEndBeforeTheWebServerWaitsForItsRequests() {
        assertThat(streams.getPhase()).isGreaterThan(WebServerApplicationContext.GRACEFUL_SHUTDOWN_PHASE);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> error(String body) {
        return (Map<String, Object>) JSON.readValue(body, new TypeReference<Map<String, Object>>() {
        }).get("error");
    }

    record RawReply(int status, Map<String, String> headers, String body) {
    }

    /** A WebSocket upgrade by hand: Java's HttpClient refuses the Upgrade header, and a socket client hides a 400. */
    static RawReply rawUpgrade(int port, String target) throws IOException {
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write(("GET " + target + " HTTP/1.1\r\nHost: localhost:" + port + "\r\nUpgrade: websocket\r\n"
                    + "Connection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                    + "Sec-WebSocket-Version: 13\r\nOrigin: " + ORIGIN + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            while (!head.toString(StandardCharsets.US_ASCII).endsWith("\r\n\r\n")) {
                int b = in.read();
                if (b < 0) {
                    break;
                }
                head.write(b);
            }
            String[] lines = head.toString(StandardCharsets.US_ASCII).split("\r\n");
            Map<String, String> headers = new java.util.HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon > 0) {
                    headers.put(lines[i].substring(0, colon).strip().toLowerCase(Locale.ROOT),
                            lines[i].substring(colon + 1).strip());
                }
            }
            int length = Integer.parseInt(headers.getOrDefault("content-length", "0"));
            String body = new String(in.readNBytes(length), StandardCharsets.UTF_8);
            return new RawReply(Integer.parseInt(lines[0].split(" ")[1]), headers, body);
        }
    }
}
