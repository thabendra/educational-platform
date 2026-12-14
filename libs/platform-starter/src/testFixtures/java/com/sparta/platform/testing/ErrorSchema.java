package com.sparta.platform.testing;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Set;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;

/**
 * Contract check: validates a reply body against components.schemas.Error of
 * contracts/openapi/common.yaml (the schema's Uuid reference is resolved in place).
 */
public final class ErrorSchema {

    private static final JsonSchema SCHEMA = load();
    private static final ObjectMapper JSON = new ObjectMapper();

    private ErrorSchema() {
    }

    /** Throws AssertionError listing every schema problem of the given JSON text. */
    public static void assertValid(String json) {
        Set<ValidationMessage> problems;
        JsonNode reply;
        try {
            reply = JSON.readTree(json);
            problems = SCHEMA.validate(reply);
        } catch (IOException e) {
            throw new AssertionError("Reply is not JSON: " + json, e);
        }
        // JSON Schema 2020-12 treats "format" as a note only, so the uuid format is checked here.
        String requestId = reply.path("error").path("requestId").asText("");
        if (!requestId.matches("^[0-9a-fA-F]{8}-([0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}$")) {
            throw new AssertionError("error.requestId is not a UUID: " + json);
        }
        if (!problems.isEmpty()) {
            throw new AssertionError("Reply does not match the Error schema of common.yaml: "
                    + problems.stream().map(ValidationMessage::getMessage).collect(Collectors.joining("; "))
                    + "\nReply: " + json);
        }
    }

    private static JsonSchema load() {
        try (InputStream in = ErrorSchema.class.getClassLoader().getResourceAsStream("sparta/contracts/common.yaml")) {
            if (in == null) {
                throw new IllegalStateException("sparta/contracts/common.yaml is not on the test class path");
            }
            JsonNode common = new YAMLMapper().readTree(in);
            JsonNode schemas = common.path("components").path("schemas");
            ObjectNode error = schemas.path("Error").deepCopy();
            ObjectNode requestId = (ObjectNode) error.path("properties").path("error").path("properties");
            requestId.set("requestId", schemas.path("Uuid").deepCopy());
            error.put("$schema", "https://json-schema.org/draft/2020-12/schema");
            return JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(error);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
