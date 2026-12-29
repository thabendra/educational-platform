package com.sparta.account;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;

/**
 * Contract checks against a schema of contracts/openapi/account-api.yaml. Its references are copied in first, from
 * the same file ({@code #/components/schemas/Email}) or from common.yaml ({@code ./common.yaml#/components/...}),
 * so the schema stands alone. JSON Schema 2020-12 only notes {@code format}: a uuid field is checked as text.
 */
public final class ContractSchema {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path DIR = Path.of(System.getProperty("sparta.contracts.dir"), "openapi");
    private static final JsonNode ACCOUNT = read("account-api.yaml");
    private static final JsonNode COMMON = read("common.yaml");

    private final JsonSchema schema;

    private ContractSchema(JsonSchema schema) {
        this.schema = schema;
    }

    /** components.schemas.{name} of account-api.yaml. */
    public static ContractSchema of(String name) {
        return of(name, ACCOUNT, "account-api.yaml");
    }

    /** components.schemas.{name} of common.yaml, e.g. AuthTokens (ACC-04). */
    public static ContractSchema ofCommon(String name) {
        return of(name, COMMON, "common.yaml");
    }

    private static ContractSchema of(String name, JsonNode doc, String file) {
        JsonNode found = doc.path("components").path("schemas").path(name);
        assertThat(found.isMissingNode()).as("schema " + name + " in " + file).isFalse();
        ObjectNode schema = (ObjectNode) inline(found, doc);
        schema.put("$schema", "https://json-schema.org/draft/2020-12/schema");
        return new ContractSchema(JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(schema));
    }

    /** Throws AssertionError listing every problem of the JSON text. */
    public void assertValid(String json) {
        Set<ValidationMessage> problems;
        try {
            problems = schema.validate(JSON.readTree(json));
        } catch (IOException e) {
            throw new AssertionError("not JSON: " + json, e);
        }
        assertThat(problems).as(json).isEmpty();
    }

    /** The operation's object in account-api.yaml, e.g. for its error codes. */
    public static JsonNode operation(String path, String method) {
        return ACCOUNT.path("paths").path(path).path(method);
    }

    private static JsonNode inline(JsonNode node, JsonNode doc) {
        if (node.isObject()) {
            JsonNode ref = node.get("$ref");
            if (ref != null && ref.isTextual()) {
                String target = ref.asText();
                JsonNode from = target.startsWith("./common.yaml") ? COMMON : doc;
                String pointer = target.substring(target.indexOf('#') + 1);
                JsonNode resolved = from.at(pointer);
                assertThat(resolved.isMissingNode()).as("reference " + target).isFalse();
                return inline(resolved, from);
            }
            ObjectNode copy = JSON.createObjectNode();
            for (Map.Entry<String, JsonNode> field : node.properties()) {
                copy.set(field.getKey(), inline(field.getValue(), doc));
            }
            return copy;
        }
        if (node.isArray()) {
            var copy = JSON.createArrayNode();
            node.forEach(item -> copy.add(inline(item, doc)));
            return copy;
        }
        return node;
    }

    private static JsonNode read(String file) {
        try {
            return new YAMLMapper().readTree(DIR.resolve(file).toFile());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
