package com.sparta.platform.testing;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * The collector configuration of deploy/helm/otel-collector/values.yaml (PLT-08), as tests use it: the layer-1 keys
 * and layer-2 patterns of transform/mask, and a runnable collector config with the same processors that writes to
 * files instead of sending on.
 */
public final class CollectorConfig {

    /** Inside the collector container: one file per signal. */
    public static final String TRACES_FILE = "/out/traces.json";
    public static final String METRICS_FILE = "/out/metrics.json";
    public static final String LOGS_FILE = "/out/logs.json";

    private static final Pattern MASK_KEY = Pattern.compile(
            "replace_all_patterns\\(log\\.attributes, \"key\", \"\\(\\?i\\)\\^(.+?)\\$\", \"(.+?)\"\\)");
    private static final Pattern BODY_PATTERN = Pattern.compile("replace_pattern\\(log\\.body, \"(.+)\", \"\\[REDACTED]\"\\)");

    private final Map<String, Object> config;

    private CollectorConfig(Map<String, Object> config) {
        this.config = config;
    }

    /** Reads values.yaml of the repository this test runs in. */
    public static CollectorConfig load() {
        Path values = repoRoot().resolve("deploy/helm/otel-collector/values.yaml");
        try (InputStream in = Files.newInputStream(values)) {
            Map<String, Object> yaml = new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
            return new CollectorConfig(map(yaml.get("config")));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + values, e);
        }
    }

    /** The repository root: the system property set by the build, else the nearest folder with settings.gradle.kts. */
    public static Path repoRoot() {
        String property = System.getProperty("sparta.repo-root");
        if (property != null) {
            return Path.of(property);
        }
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null && !Files.exists(dir.resolve("settings.gradle.kts"))) {
            dir = dir.getParent();
        }
        if (dir == null) {
            throw new IllegalStateException("No repository root above " + Path.of("").toAbsolutePath());
        }
        return dir;
    }

    /** The OTTL statements of transform/mask for logs, in order. */
    public List<String> logStatements() {
        return strings(map(map(config.get("processors")).get("transform/mask")).get("log_statements"));
    }

    /** The layer-1 keys: each statement renames any casing of a key to that key. */
    public List<String> maskedKeys() {
        List<String> keys = new ArrayList<>();
        for (String statement : logStatements()) {
            Matcher m = MASK_KEY.matcher(statement);
            if (m.matches()) {
                if (!m.group(1).equals(m.group(2))) {
                    throw new IllegalStateException("Renames " + m.group(1) + " to " + m.group(2) + ": " + statement);
                }
                keys.add(m.group(2));
            }
        }
        return keys;
    }

    /** The layer-2 patterns used on the log body, as Java regular expressions (OTTL's \\ becomes \). */
    public List<String> redactionPatterns() {
        List<String> patterns = new ArrayList<>();
        for (String statement : logStatements()) {
            Matcher m = BODY_PATTERN.matcher(statement);
            if (m.matches()) {
                patterns.add(m.group(1).replace("\\\\", "\\"));
            }
        }
        return patterns;
    }

    /**
     * A collector config for tests: OTLP gRPC in, the processors of values.yaml (without memory_limiter, which needs
     * container limits), a short batch, and one file exporter per signal.
     */
    public String forTests() {
        Map<String, Object> processors = new LinkedHashMap<>(map(config.get("processors")));
        processors.remove("memory_limiter");
        processors.put("batch", Map.of("timeout", "200ms"));

        Map<String, Object> exporters = new LinkedHashMap<>();
        exporters.put("file/traces", Map.of("path", TRACES_FILE, "flush_interval", "200ms"));
        exporters.put("file/metrics", Map.of("path", METRICS_FILE, "flush_interval", "200ms"));
        exporters.put("file/logs", Map.of("path", LOGS_FILE, "flush_interval", "200ms"));

        Map<String, Object> pipelines = new LinkedHashMap<>();
        map(map(config.get("service")).get("pipelines")).forEach((signal, pipeline) -> {
            List<String> steps = new ArrayList<>(strings(map(pipeline).get("processors")));
            steps.remove("memory_limiter");
            pipelines.put(signal, Map.of("receivers", List.of("otlp"), "processors", steps,
                    "exporters", List.of("file/" + signal)));
        });

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("receivers", Map.of("otlp", Map.of("protocols", Map.of("grpc", Map.of("endpoint", "0.0.0.0:4317")))));
        result.put("processors", processors);
        result.put("exporters", exporters);
        result.put("service", Map.of("pipelines", pipelines));
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        return new Yaml(options).dump(result);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?>)) {
            throw new IllegalStateException("Expected a map in values.yaml, found " + value);
        }
        return (Map<String, Object>) value;
    }

    private static List<String> strings(Object value) {
        if (!(value instanceof List<?> list)) {
            throw new IllegalStateException("Expected a list in values.yaml, found " + value);
        }
        return list.stream().map(String::valueOf).toList();
    }
}
