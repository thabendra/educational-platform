package com.sparta.contracts.test;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * CON-01 AC-5: a change that adds an optional field and raises schemaVersion by one leaves every message sent before
 * it valid, because those can still be in a queue (4 days, 14 in a DLQ). The change is made to a copy of the real
 * events.yaml, as a pull request would make it. (CI's side, that such a change is not breaking, is
 * deploy/ci/test_asyncapi_breaking.py.)
 */
class EventEvolutionTest {

    private static final String TYPE = "video.published";
    private static final String FIELD = "subtitleLanguage";

    /** events.yaml with {@code field} added to {@code type}'s payload, optional, and its schemaVersion + 1. */
    @SuppressWarnings("unchecked")
    private static EventSchemas withOptionalField(String type, String field) {
        Map<String, Object> root = EventSchemas.contractTree();
        var messages = (Map<String, Object>) ((Map<String, Object>) root.get("components")).get("messages");
        Map<String, Object> message = messages.values().stream().map(m -> (Map<String, Object>) m)
                .filter(m -> type.equals(m.get("name"))).findFirst().orElseThrow();
        var own = (Map<String, Object>) ((List<Object>) ((Map<String, Object>) message.get("payload")).get("allOf"))
                .get(1);
        var properties = (Map<String, Object>) own.get("properties");
        int current = (Integer) ((Map<String, Object>) properties.get("schemaVersion")).get("const");
        properties.put("schemaVersion", Map.of("const", current + 1));

        // New maps, never changing the read ones: SnakeYAML may share one object between anchors.
        var payload = new LinkedHashMap<>((Map<String, Object>) properties.get("payload"));
        var fields = new LinkedHashMap<>((Map<String, Object>) payload.get("properties"));
        fields.put(field, Map.of("type", new ArrayList<>(List.of("string", "null"))));
        payload.put("properties", fields);
        properties.put("payload", payload);
        return EventSchemas.of(root);
    }

    @Test
    void theOldExampleWithoutTheFieldIsStillValid() {
        EventSchemas changed = withOptionalField(TYPE, FIELD);

        assertThat(changed.schemaVersion(TYPE)).isEqualTo(EventSchemas.contract().schemaVersion(TYPE) + 1);
        String old = EventExamples.of(TYPE);
        assertThat(old).contains("\"schemaVersion\":1").doesNotContain(FIELD);
        assertThat(EventContract.problems(changed, TYPE, old)).isEmpty();
    }

    @Test
    void theNewVersionMaySendTheFieldOrLeaveItOut() {
        EventSchemas changed = withOptionalField(TYPE, FIELD);
        String v2 = EventExamples.of(TYPE).replace("\"schemaVersion\":1", "\"schemaVersion\":2");

        assertThat(EventContract.problems(changed, TYPE, v2)).isEmpty();
        assertThat(EventContract.problems(changed, TYPE, v2.replace("\"payload\":{", "\"payload\":{\"" + FIELD
                + "\":\"en\","))).isEmpty();
        // Before the change the field is unknown to the contract (payloads are closed).
        assertThat(EventContract.problems(EventSchemas.contract(), TYPE, v2.replace("\"payload\":{",
                "\"payload\":{\"" + FIELD + "\":\"en\","))).isNotEmpty();
    }

    @Test
    void aVersionNotYetDefinedOrBelowOneFails() {
        EventSchemas changed = withOptionalField(TYPE, FIELD);
        String old = EventExamples.of(TYPE);

        assertThat(EventContract.problems(changed, TYPE, old.replace("\"schemaVersion\":1", "\"schemaVersion\":3")))
                .anyMatch(p -> p.startsWith("/schemaVersion: "));
        assertThat(EventContract.problems(changed, TYPE, old.replace("\"schemaVersion\":1", "\"schemaVersion\":0")))
                .anyMatch(p -> p.startsWith("/schemaVersion: "));
    }

    @Test
    void onlyTheChangedTypeMoves() {
        EventSchemas changed = withOptionalField(TYPE, FIELD);

        assertThat(changed.schemaVersion("video.deleted")).isEqualTo(EventSchemas.contract().schemaVersion("video.deleted"));
        assertThat(EventSchemas.contract().schemaVersion(TYPE)).isEqualTo(1);    // the shared contract is untouched
        assertThat(changed.schemaVersion("process.video")).isZero();             // work messages have no version
    }
}
