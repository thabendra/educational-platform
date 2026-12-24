package com.sparta.contracts.test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * A valid example message of every type of contracts/asyncapi/events.yaml, built from its schema (CON-01 test_data),
 * so it always matches the current contract:
 *
 * <pre>{@code
 * handler.handle(EventExamples.of("video.published"));                 // what a sender sends today
 * handler.handle(EventExamples.withUnknownField("video.published"));   // what a newer sender may send
 * }</pre>
 *
 * <p>Every field is filled, optional ones too, with a real value (not null): a const or the first enum value, the
 * minimum of a number (else 1), true, one item in a list, a fixed time, and a UUID made from the field's path. The
 * same type gives the same JSON on every run, so a failing test can always be repeated (its eventId too, so feeding an
 * example twice is a duplicate). For an event the JSON is the whole Envelope; for a work-queue message, its body.
 */
public final class EventExamples {

    /** The field {@link #withUnknownField} adds: a newer sender's field that this code does not know. */
    public static final String UNKNOWN_FIELD = "fieldAddedLater";

    static final String TIME = "2026-01-01T00:00:00.000Z";

    private static final ObjectMapper JSON = new ObjectMapper();

    private EventExamples() {
    }

    /** Every message type of events.yaml, in its order: the 30 events, then the 2 work-queue messages. */
    public static List<String> types() {
        return EventSchemas.contract().types();
    }

    /** A valid message of this type, as JSON. An unknown type throws AssertionError. */
    public static String of(String type) {
        return write(value(EventSchemas.contract().merged(type), "$"));
    }

    /**
     * {@link #of} with one more field, {@value #UNKNOWN_FIELD}, in the payload (and in the Envelope of an event), as a
     * newer sender may send it. Not valid against the schema of today (payloads are additionalProperties false); a
     * listener must still read it, ignoring the field (NFR-CO-08).
     */
    public static String withUnknownField(String type) {
        try {
            ObjectNode message = (ObjectNode) JSON.readTree(of(type));
            message.put(UNKNOWN_FIELD, "sent by a newer sender");
            if (EventSchemas.contract().enveloped(type)) {
                ((ObjectNode) message.get("payload")).put(UNKNOWN_FIELD, "sent by a newer sender");
            }
            return JSON.writeValueAsString(message);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("example of " + type + " is not JSON", e);
        }
    }

    // ── Building a value from a schema ──────────────────────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    static Object value(Map<String, Object> schema, String path) {
        if (schema.containsKey("const")) {
            return schema.get("const");
        }
        if (schema.get("enum") instanceof List<?> values) {
            return values.stream().filter(v -> v != null).findFirst().orElse(null);
        }
        return switch (type(schema)) {
            case "object" -> {
                Map<String, Object> object = new LinkedHashMap<>();
                if (schema.get("properties") instanceof Map<?, ?> properties) {
                    properties.forEach((name, property) -> object.put(String.valueOf(name),
                            value((Map<String, Object>) property, path + "." + name)));
                }
                yield object;
            }
            case "array" -> List.of(value(schema.get("items") instanceof Map<?, ?> items
                    ? (Map<String, Object>) items : Map.of(), path + "[0]"));
            case "string" -> switch (String.valueOf(schema.get("format"))) {
                case "uuid" -> UUID.nameUUIDFromBytes(path.getBytes(StandardCharsets.UTF_8)).toString();
                case "date-time" -> TIME;
                default -> path.substring(path.lastIndexOf('.') + 1) + " example";
            };
            case "integer" -> integer(schema);
            case "number" -> 1.5;
            case "boolean" -> true;
            case "null" -> null;
            default -> path.substring(path.lastIndexOf('.') + 1) + " example";
        };
    }

    /** The schema's type; of {@code [string, 'null']} the one that is not null (an example is never null). */
    private static String type(Map<String, Object> schema) {
        Object type = schema.get("type");
        if (type instanceof List<?> types) {
            return types.stream().map(String::valueOf).filter(t -> !"null".equals(t)).findFirst().orElse("null");
        }
        return type == null ? "" : String.valueOf(type);
    }

    private static long integer(Map<String, Object> schema) {
        long value = schema.get("minimum") instanceof Number min ? min.longValue() : 1;
        if (schema.get("maximum") instanceof Number max && max.longValue() < value) {
            value = max.longValue();
        }
        return value;
    }

    private static String write(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
