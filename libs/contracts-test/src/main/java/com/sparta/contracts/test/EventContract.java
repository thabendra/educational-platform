package com.sparta.contracts.test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;

/**
 * The contract check of CON-01: a message, as JSON, against its schema in contracts/asyncapi/events.yaml.
 *
 * <pre>{@code
 * // a sender's test, on what reached the outbox (the Envelope is checked too)
 * EventContract.assertValid("video.published", envelopeJson);
 * // a work-queue message is its own body
 * EventContract.assertValid("process.video", jobJson);
 * }</pre>
 *
 * <p>Fails with an AssertionError listing every problem (the JSON path and what is wrong), for an unknown type, for
 * JSON that does not parse, and for a message larger than the queues take (x-queue-defaults.maxMessageBytes).
 */
public final class EventContract {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonSchemaFactory FACTORY = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
    /** Draft 2020-12 treats format (uuid, date-time) as a note only; the contract means it, so it is checked. */
    private static final SchemaValidatorsConfig CONFIG = SchemaValidatorsConfig.builder()
            .formatAssertionsEnabled(true)
            .build();
    private static final Map<String, JsonSchema> SCHEMAS = new ConcurrentHashMap<>();

    private EventContract() {
    }

    /**
     * Passes when {@code json} is a valid message of {@code type}: for an event the whole Envelope with its payload,
     * for a work-queue message its body.
     *
     * @throws AssertionError naming every difference from events.yaml
     */
    public static void assertValid(String type, String json) {
        List<String> problems = problems(type, json);
        if (!problems.isEmpty()) {
            throw new AssertionError(type + " does not match contracts/asyncapi/events.yaml:\n  "
                    + String.join("\n  ", problems) + "\nMessage: " + json);
        }
    }

    /**
     * Every difference from events.yaml, empty when the message is valid. An unknown type throws AssertionError. An
     * event may carry any schemaVersion of its type up to the current one: older messages are still in queues.
     */
    public static List<String> problems(String type, String json) {
        return problems(EventSchemas.contract(), SCHEMAS.computeIfAbsent(type,
                t -> schema(EventSchemas.contract(), t)), json);
    }

    /** The same check against other schemas: a changed copy of the contract in a test (AC-5). */
    static List<String> problems(EventSchemas schemas, String type, String json) {
        return problems(schemas, schema(schemas, type), json);
    }

    private static List<String> problems(EventSchemas schemas, JsonSchema schema, String json) {
        if (json == null) {
            return List.of("the message is null");
        }
        int bytes = json.getBytes(StandardCharsets.UTF_8).length;
        int max = schemas.maxMessageBytes();
        JsonNode message;
        try {
            message = JSON.readTree(json);
        } catch (JsonProcessingException e) {
            return List.of("the message is not JSON: " + e.getOriginalMessage());
        }
        List<String> problems = schema.validate(message).stream()
                .map(ValidationMessage::getMessage)
                .sorted()
                .collect(Collectors.toList());
        if (bytes > max) {
            problems.add("the message is " + bytes + " bytes; SNS and SQS take at most " + max);
        }
        return problems;
    }

    private static JsonSchema schema(EventSchemas schemas, String type) {
        return FACTORY.getSchema(JSON.valueToTree(schemas.validationSchema(type)), CONFIG);
    }
}
