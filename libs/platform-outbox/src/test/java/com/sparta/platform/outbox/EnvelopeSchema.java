package com.sparta.platform.outbox;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;

/**
 * Contract check (PLT-04 tests.contract): a topic message body against components.schemas.Envelope of
 * contracts/asyncapi/events.yaml. Each event's own payload schema is checked by CON-01's helper, once it exists.
 */
final class EnvelopeSchema {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonSchema SCHEMA = load();

    private EnvelopeSchema() {
    }

    /** Throws AssertionError listing every schema problem of the given body. */
    static void assertValid(String body) {
        Set<ValidationMessage> problems;
        try {
            problems = SCHEMA.validate(JSON.readTree(body));
        } catch (IOException e) {
            throw new AssertionError("Message body is not JSON: " + body, e);
        }
        if (!problems.isEmpty()) {
            throw new AssertionError("Message body does not match the Envelope of events.yaml: "
                    + problems.stream().map(ValidationMessage::getMessage).collect(Collectors.joining("; "))
                    + "\nBody: " + body);
        }
    }

    @SuppressWarnings("unchecked")
    private static JsonSchema load() {
        try (InputStream in = EnvelopeSchema.class.getClassLoader()
                .getResourceAsStream("sparta/contracts/events.yaml")) {
            if (in == null) {
                throw new IllegalStateException("sparta/contracts/events.yaml is not on the test class path");
            }
            // Resolves the file's YAML anchors; events.yaml (our own contract) has more than SnakeYAML's default 50.
            var options = new LoaderOptions();
            options.setMaxAliasesForCollections(10_000);
            Map<String, Object> events = new Yaml(options).load(in);
            JsonNode envelope = JSON.valueToTree(((Map<String, Object>) ((Map<String, Object>) events
                    .get("components")).get("schemas")).get("Envelope"));
            ObjectNode schema = envelope.deepCopy();
            schema.put("$schema", "https://json-schema.org/draft/2020-12/schema");
            return JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(schema);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
