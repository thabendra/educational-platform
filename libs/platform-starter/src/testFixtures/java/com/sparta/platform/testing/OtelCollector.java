package com.sparta.platform.testing;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The OpenTelemetry collector with the processors of deploy/helm/otel-collector/values.yaml (PLT-08), writing what it
 * receives to files the test reads back. For tests that run in `agentTest` (sparta.agent-test): the agent in the test
 * JVM exports to localhost on the port that task picked, so the container listens on that fixed host port.
 */
public final class OtelCollector extends GenericContainer<OtelCollector> {

    /** The same image as deploy/helm/otel-collector/values.yaml. */
    public static final String IMAGE = "otel/opentelemetry-collector-contrib:0.167.0";

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String CONFIG = "/etc/otelcol-contrib/config.yaml";

    /** A record the collector wrote: a span, a log record or one metric point, flattened. */
    public record Item(String name, String body, String traceId, String spanId, String parentSpanId,
            Map<String, String> attributes, Map<String, String> resource) {
    }

    public OtelCollector() {
        super(IMAGE);
        String port = System.getProperty("sparta.test.otlp-port");
        if (port == null) {
            throw new IllegalStateException("No sparta.test.otlp-port: run this test with the agentTest task");
        }
        addFixedExposedPort(Integer.parseInt(port), 4317);
        withCopyToContainer(Transferable.of(CollectorConfig.load().forTests()), CONFIG);
        // Empty files anyone may write: the collector runs as a non-root user and only appends to them.
        for (String file : List.of(CollectorConfig.TRACES_FILE, CollectorConfig.METRICS_FILE, CollectorConfig.LOGS_FILE)) {
            withCopyToContainer(Transferable.of(new byte[0], 0666), file);
        }
        withCommand("--config=" + CONFIG);
        waitingFor(Wait.forLogMessage(".*Everything is ready.*", 1).withStartupTimeout(Duration.ofSeconds(60)));
    }

    public List<Item> spans() {
        List<Item> items = new ArrayList<>();
        for (JsonNode line : lines(CollectorConfig.TRACES_FILE)) {
            for (JsonNode rs : line.path("resourceSpans")) {
                Map<String, String> resource = attributes(rs.path("resource").path("attributes"));
                for (JsonNode ss : rs.path("scopeSpans")) {
                    for (JsonNode span : ss.path("spans")) {
                        items.add(new Item(span.path("name").asString(""), "", span.path("traceId").asString(""),
                                span.path("spanId").asString(""), span.path("parentSpanId").asString(""),
                                attributes(span.path("attributes")), resource));
                    }
                }
            }
        }
        return items;
    }

    public List<Item> logs() {
        List<Item> items = new ArrayList<>();
        for (JsonNode line : lines(CollectorConfig.LOGS_FILE)) {
            for (JsonNode rl : line.path("resourceLogs")) {
                Map<String, String> resource = attributes(rl.path("resource").path("attributes"));
                for (JsonNode sl : rl.path("scopeLogs")) {
                    for (JsonNode log : sl.path("logRecords")) {
                        items.add(new Item("", value(log.path("body")), log.path("traceId").asString(""),
                                log.path("spanId").asString(""), "", attributes(log.path("attributes")), resource));
                    }
                }
            }
        }
        return items;
    }

    /** One item per metric data point; name is the metric name. */
    public List<Item> metrics() {
        List<Item> items = new ArrayList<>();
        for (JsonNode line : lines(CollectorConfig.METRICS_FILE)) {
            for (JsonNode rm : line.path("resourceMetrics")) {
                Map<String, String> resource = attributes(rm.path("resource").path("attributes"));
                for (JsonNode sm : rm.path("scopeMetrics")) {
                    for (JsonNode metric : sm.path("metrics")) {
                        for (String kind : List.of("sum", "gauge", "histogram", "exponentialHistogram", "summary")) {
                            for (JsonNode point : metric.path(kind).path("dataPoints")) {
                                items.add(new Item(metric.path("name").asString(""), "", "", "", "",
                                        attributes(point.path("attributes")), resource));
                            }
                        }
                    }
                }
            }
        }
        return items;
    }

    /** Waits until {@code read} returns an item matching {@code match}; fails with what it saw after 20 s. */
    public Item await(Supplier<List<Item>> read, Predicate<Item> match, String what) {
        long end = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        List<Item> seen = List.of();
        while (System.nanoTime() < end) {
            seen = read.get();
            for (Item item : seen) {
                if (match.test(item)) {
                    return item;
                }
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("No " + what + " within 20 s; the collector wrote " + seen.size() + " items: "
                + seen.stream().limit(30).toList());
    }

    private List<JsonNode> lines(String file) {
        String text = copyFileFromContainer(file, in -> new String(in.readAllBytes(), StandardCharsets.UTF_8));
        List<JsonNode> result = new ArrayList<>();
        for (String line : text.split("\n")) {
            if (!line.isBlank()) {
                result.add(JSON.readTree(line));
            }
        }
        return result;
    }

    private static Map<String, String> attributes(JsonNode list) {
        Map<String, String> result = new LinkedHashMap<>();
        for (JsonNode a : list) {
            result.put(a.path("key").asString(""), value(a.path("value")));
        }
        return result;
    }

    private static String value(JsonNode value) {
        for (String kind : List.of("stringValue", "intValue", "doubleValue", "boolValue")) {
            if (value.has(kind)) {
                return value.get(kind).asString();
            }
        }
        return value.isMissingNode() ? "" : value.toString();
    }
}
