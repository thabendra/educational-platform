package com.sparta.contracts.test;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * The schema of every message type of contracts/asyncapi/events.yaml (bundled in this jar), as one self-contained
 * JSON Schema: local {@code $ref}s replaced by what they point to, and for {@link #merged} the {@code allOf} of an
 * event (the Envelope and the event's own part) merged into one object schema. Read once, shared by
 * {@link EventContract} and {@link EventExamples}.
 */
final class EventSchemas {

    static final String RESOURCE = "sparta/contracts/events.yaml";
    static final String DRAFT = "https://json-schema.org/draft/2020-12/schema";

    private static final EventSchemas CONTRACT = load();

    /** Message type -> its payload schema with $refs resolved (events keep their allOf). */
    private final Map<String, Map<String, Object>> resolved;
    private final int maxMessageBytes;

    private EventSchemas(Map<String, Map<String, Object>> resolved, int maxMessageBytes) {
        this.resolved = resolved;
        this.maxMessageBytes = maxMessageBytes;
    }

    static EventSchemas contract() {
        return CONTRACT;
    }

    /** Every type, in the order of events.yaml (30 events, then the 2 work-queue messages). */
    List<String> types() {
        return List.copyOf(resolved.keySet());
    }

    /** True for an event (inside the Envelope), false for a work-queue message (its own body). */
    boolean enveloped(String type) {
        return require(type).containsKey("allOf");
    }

    /** components.x-queue-defaults.maxMessageBytes: the SNS and SQS limit a message must stay under. */
    int maxMessageBytes() {
        return maxMessageBytes;
    }

    /** The schemaVersion an event of {@code type} is sent with now (its const); 0 for a work-queue message. */
    int schemaVersion(String type) {
        return merged(type).get("properties") instanceof Map<?, ?> properties
                && properties.get("schemaVersion") instanceof Map<?, ?> version
                && version.get("const") instanceof Integer n ? n : 0;
    }

    /**
     * The schema to validate against: self-contained, with the draft it is written in. An event's schemaVersion may
     * be any from 1 to the current one: a message sent before a field was added can still be in a queue, and
     * listeners accept every version of their type (CON-01). Senders always send the current one (EventTypes).
     */
    @SuppressWarnings("unchecked")
    Map<String, Object> validationSchema(String type) {
        Map<String, Object> schema = (Map<String, Object>) resolve(Map.of(), require(type), Set.of());   // a copy
        int current = schemaVersion(type);
        if (current > 0 && schema.get("allOf") instanceof List<?> parts) {
            for (Object part : parts) {
                if (part instanceof Map<?, ?> p && p.get("properties") instanceof Map<?, ?> properties
                        && properties.get("schemaVersion") instanceof Map<?, ?> version && version.containsKey("const")) {
                    ((Map<String, Object>) properties).put("schemaVersion",
                            Map.of("type", "integer", "minimum", 1, "maximum", current));
                }
            }
        }
        schema.put("$schema", DRAFT);
        return schema;
    }

    /** The schema with allOf merged into one object schema (properties merged, required joined): to build examples. */
    Map<String, Object> merged(String type) {
        return mergeAllOf(require(type));
    }

    private Map<String, Object> require(String type) {
        Map<String, Object> schema = resolved.get(type);
        if (schema == null) {
            throw new AssertionError("No message type " + type + " in contracts/asyncapi/events.yaml; it has: "
                    + String.join(", ", resolved.keySet()));
        }
        return schema;
    }

    // ── Reading ──────────────────────────────────────────────────────────────────────────────────────────────

    private static EventSchemas load() {
        return of(contractTree());
    }

    /** events.yaml as read by SnakeYAML: a fresh tree on every call, so a test may change its own copy. */
    static Map<String, Object> contractTree() {
        try (InputStream in = EventSchemas.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException(RESOURCE + " is not on the class path (it is bundled in contracts-test)");
            }
            var options = new LoaderOptions();
            options.setMaxAliasesForCollections(10_000);       // our own contract shares schemas through YAML anchors
            return new Yaml(new SafeConstructor(options)).load(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The schemas of an AsyncAPI tree: the contract's, or a changed copy of it in a test (CON-01 AC-5). */
    @SuppressWarnings("unchecked")
    static EventSchemas of(Map<String, Object> root) {
        Map<String, Object> components = (Map<String, Object>) root.get("components");
        Map<String, Object> messages = (Map<String, Object>) components.get("messages");

        Map<String, Map<String, Object>> resolved = new LinkedHashMap<>();
        for (Object message : messages.values()) {
            Map<String, Object> m = (Map<String, Object>) message;
            resolved.put((String) m.get("name"), (Map<String, Object>) resolve(root, m.get("payload"), Set.of()));
        }
        Map<String, Object> defaults = (Map<String, Object>) components.get("x-queue-defaults");
        int maxBytes = defaults != null && defaults.get("maxMessageBytes") instanceof Integer n ? n : 65_536;
        return new EventSchemas(Collections.unmodifiableMap(resolved), maxBytes);
    }

    /**
     * A copy of the node with every local $ref ({@code #/components/...}) replaced by its target. Copies, never
     * changes: SnakeYAML gives one shared object for each anchor. A $ref loop stops at its second visit.
     */
    @SuppressWarnings("unchecked")
    static Object resolve(Map<String, Object> root, Object node, Set<String> seen) {
        if (node instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            list.forEach(item -> copy.add(resolve(root, item, seen)));
            return copy;
        }
        if (!(node instanceof Map<?, ?> map)) {
            return node;
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        if (map.get("$ref") instanceof String ref && ref.startsWith("#/")) {
            if (seen.contains(ref)) {
                return copy;
            }
            Object target = root;
            for (String part : ref.substring(2).split("/")) {
                target = target instanceof Map<?, ?> m ? m.get(part.replace("~1", "/").replace("~0", "~")) : null;
            }
            if (target == null) {
                throw new IllegalStateException("events.yaml: " + ref + " points to nothing");
            }
            Set<String> deeper = new LinkedHashSet<>(seen);
            deeper.add(ref);
            copy.putAll((Map<String, Object>) resolve(root, target, deeper));
        }
        map.forEach((key, value) -> {
            if (!"$ref".equals(key)) {
                copy.put(String.valueOf(key), resolve(root, value, seen));
            }
        });
        return copy;
    }

    /** allOf parts merged into the schema itself, recursively: maps merge key by key, required lists join. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> mergeAllOf(Map<String, Object> schema) {
        Map<String, Object> merged = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : schema.entrySet()) {
            if (!"allOf".equals(entry.getKey())) {
                merged.put(entry.getKey(), entry.getValue());
            }
        }
        if (schema.get("allOf") instanceof List<?> parts) {
            for (Object part : parts) {
                merged = mergeMaps(merged, mergeAllOf((Map<String, Object>) part));
            }
        }
        if (merged.get("properties") instanceof Map<?, ?> properties) {
            Map<String, Object> mergedProperties = new LinkedHashMap<>();
            properties.forEach((name, property) -> mergedProperties.put(String.valueOf(name),
                    property instanceof Map<?, ?> p ? mergeAllOf((Map<String, Object>) p) : property));
            merged.put("properties", mergedProperties);
        }
        return merged;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mergeMaps(Map<String, Object> base, Map<String, Object> extra) {
        Map<String, Object> merged = new LinkedHashMap<>(base);
        extra.forEach((key, value) -> {
            Object existing = merged.get(key);
            if ("required".equals(key) && existing instanceof List<?> a && value instanceof List<?> b) {
                Set<Object> joined = new LinkedHashSet<>(a);
                joined.addAll(b);
                merged.put(key, new ArrayList<>(joined));
            } else if (existing instanceof Map<?, ?> a && value instanceof Map<?, ?> b) {
                merged.put(key, mergeMaps((Map<String, Object>) a, (Map<String, Object>) b));
            } else {
                merged.put(key, value);
            }
        });
        return merged;
    }
}
