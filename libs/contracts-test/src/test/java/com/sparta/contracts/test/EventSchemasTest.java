package com.sparta.contracts.test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

/** $refs and allOf of events.yaml become one self-contained schema per type. */
class EventSchemasTest {

    @Test
    @SuppressWarnings("unchecked")
    void aRefIsReplacedByACopyOfItsTarget() {
        Map<String, Object> uuid = new LinkedHashMap<>(Map.of("type", "string", "format", "uuid"));
        Map<String, Object> root = Map.of("components", Map.of("schemas", Map.of("Id", uuid)));

        Object resolved = EventSchemas.resolve(root, Map.of("$ref", "#/components/schemas/Id", "description", "d"), Set.of());

        assertThat(resolved).isEqualTo(Map.of("type", "string", "format", "uuid", "description", "d"));
        ((Map<String, Object>) resolved).put("type", "changed");
        assertThat(uuid.get("type")).isEqualTo("string");          // anchors are shared objects: never changed
    }

    @Test
    void aRefLoopStopsAndAMissingTargetFails() {
        Map<String, Object> root = Map.of("components", Map.of("schemas",
                Map.of("A", Map.of("properties", Map.of("a", Map.of("$ref", "#/components/schemas/A"))))));

        Object resolved = EventSchemas.resolve(root, Map.of("$ref", "#/components/schemas/A"), Set.of());
        assertThat(resolved).isEqualTo(Map.of("properties", Map.of("a", Map.of())));

        assertThatThrownBy(() -> EventSchemas.resolve(root, Map.of("$ref", "#/components/schemas/B"), Set.of()))
                .hasMessageContaining("#/components/schemas/B points to nothing");
    }

    @Test
    void allOfMergesPropertiesAndJoinsRequired() {
        Map<String, Object> schema = Map.of("allOf", List.of(
                Map.of("type", "object", "required", List.of("eventId", "payload"),
                        "properties", Map.of("type", Map.of("type", "string"), "payload", Map.of("type", "object"))),
                Map.of("type", "object", "required", List.of("payload"),
                        "properties", Map.of("type", Map.of("const", "video.published"),
                                "payload", Map.of("required", List.of("videoId"))))));

        Map<String, Object> merged = EventSchemas.mergeAllOf(schema);

        assertThat(merged).doesNotContainKey("allOf");
        assertThat(merged.get("required")).isEqualTo(List.of("eventId", "payload"));
        assertThat(merged.get("properties")).isEqualTo(Map.of(
                "type", Map.of("type", "string", "const", "video.published"),
                "payload", Map.of("type", "object", "required", List.of("videoId"))));
    }

    @Test
    void theContractIsReadWithItsLimits() {
        EventSchemas contract = EventSchemas.contract();

        assertThat(contract.types()).hasSize(32).startsWith("account.created").endsWith("process.video", "processing.result");
        assertThat(contract.enveloped("account.created")).isTrue();
        assertThat(contract.enveloped("process.video")).isFalse();
        assertThat(contract.maxMessageBytes()).isEqualTo(65_536);
        assertThat(contract.validationSchema("process.video")).containsEntry("$schema", EventSchemas.DRAFT);
    }
}
