package com.sparta.worker.upload;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * An HTTP proxy between the CRT client and LocalStack, which can't refuse requests itself (its fault injection is a
 * paid feature, D96). It answers every n-th PUT with S3's {@code 503 SlowDown}, but never the same key twice, so the
 * SDK's retries always win and the test is never lucky or unlucky. A key named by {@link #refuseAlways} is refused
 * every time. It records the keys whose PUT succeeded, in the order they were answered (AC-2).
 */
final class S3FaultProxy implements AutoCloseable {

    /** Headers the proxy's own HTTP connections set themselves. */
    private static final Set<String> HOP_BY_HOP = Set.of("connection", "content-length", "expect", "host",
            "keep-alive", "proxy-connection", "te", "transfer-encoding", "upgrade");
    private static final byte[] SLOW_DOWN = ("<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code>SlowDown</Code>"
            + "<Message>Please reduce your request rate.</Message></Error>").getBytes(UTF_8);

    private final URI target;
    private final int refuseEvery;
    private final HttpServer server;
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private final AtomicInteger puts = new AtomicInteger();
    private final Set<String> refusedOnce = ConcurrentHashMap.newKeySet();
    private final Set<String> refusedAlways = ConcurrentHashMap.newKeySet();
    private final List<String> written = Collections.synchronizedList(new ArrayList<>());

    /** @param refuseEvery refuse every n-th PUT; 0 refuses none */
    S3FaultProxy(URI target, int refuseEvery) throws IOException {
        this.target = target;
        this.refuseEvery = refuseEvery;
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::handle);
        server.setExecutor(threads);
        server.start();
    }

    String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Every PUT of this path ({@code /bucket/key}) gets 503. */
    void refuseAlways(String path) {
        refusedAlways.add(path);
    }

    /** PUTs answered 503. */
    int refused() {
        return refusedOnce.size();
    }

    /** The paths ({@code /bucket/key}) written, in order. */
    List<String> written() {
        synchronized (written) {
            return List.copyOf(written);
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            byte[] body = exchange.getRequestBody().readAllBytes();
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getRawPath();
            boolean put = "PUT".equals(method);
            if (put && refuse(path)) {
                exchange.getResponseHeaders().set("Content-Type", "application/xml");
                exchange.sendResponseHeaders(503, SLOW_DOWN.length);
                exchange.getResponseBody().write(SLOW_DOWN);
                return;
            }
            forward(exchange, method, body, put, path);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean refuse(String path) {
        if (refusedAlways.contains(path)) {
            return true;
        }
        return refuseEvery > 0 && puts.incrementAndGet() % refuseEvery == 0 && refusedOnce.add(path);
    }

    private void forward(HttpExchange exchange, String method, byte[] body, boolean put, String path)
            throws IOException, InterruptedException {
        String query = exchange.getRequestURI().getRawQuery();
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(target + path + (query == null ? ""
                : "?" + query))).method(method, body.length == 0 ? BodyPublishers.noBody()
                : BodyPublishers.ofByteArray(body));
        exchange.getRequestHeaders().forEach((name, values) -> {
            if (!HOP_BY_HOP.contains(name.toLowerCase(Locale.ROOT))) {
                values.forEach(value -> request.header(name, value));
            }
        });
        HttpResponse<byte[]> answer = client.send(request.build(), BodyHandlers.ofByteArray());
        answer.headers().map().forEach((name, values) -> {
            if (!HOP_BY_HOP.contains(name.toLowerCase(Locale.ROOT))) {
                exchange.getResponseHeaders().put(name, values);
            }
        });
        if (put && answer.statusCode() / 100 == 2) {
            written.add(path);
        }
        byte[] reply = answer.body();
        boolean noBody = reply.length == 0 || "HEAD".equals(method);
        exchange.sendResponseHeaders(answer.statusCode(), noBody ? -1 : reply.length);
        if (!noBody) {
            exchange.getResponseBody().write(reply);
        }
    }

    @Override
    public void close() {
        server.stop(0);
        threads.close();
        client.close();
    }
}
