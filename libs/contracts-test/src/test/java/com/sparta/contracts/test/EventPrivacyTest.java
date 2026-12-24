package com.sparta.contracts.test;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * CON-01 AC-7 (NFR-PR-01, NFR-PR-03): events go to many services, so no payload carries private or secret data, and
 * every payload is closed (additionalProperties false), so nothing else can slip in. A check of field names, until
 * PLT-18's privacy check of events.yaml replaces it. A storage key (thumbKey, rawKey) is a path, not a secret.
 */
class EventPrivacyTest {

    /** Denied wherever they appear in the lower-case name: passwordHash, resetToken, contactemail. */
    private static final List<String> DENIED_PARTS = List.of("password", "passwd", "secret", "token", "email", "phone");
    /** Denied as a whole word of the camelCase name only: ipAddress, but not "description" for ip. */
    private static final Set<String> DENIED_WORDS = Set.of("ip", "ssn", "dob", "otp", "pin", "card", "iban", "mobile",
            "birth", "birthday", "address", "salt", "hash", "credential", "credentials", "apikey");

    static Stream<String> types() {
        return EventSchemas.contract().types().stream();
    }

    @ParameterizedTest
    @MethodSource("types")
    void noPrivateOrSecretFieldAndEveryPayloadIsClosed(String type) {
        List<String> problems = new ArrayList<>();
        check(payload(type), "", problems);
        assertThat(problems).as(type + " in contracts/asyncapi/events.yaml").isEmpty();
    }

    @Test
    void theCheckFindsPrivateNamesAndLeavesPublicOnes() {
        assertThat(List.of("email", "contactEmail", "phoneNumber", "ipAddress", "resetToken", "passwordHash",
                "dateOfBirth", "cardNumber", "apiKey")).allMatch(EventPrivacyTest::isPrivate);
        assertThat(List.of("username", "firstName", "description", "thumbKey", "rawKey", "participants", "pinned",
                "shipped")).noneMatch(EventPrivacyTest::isPrivate);
    }

    @Test
    void anOpenPayloadIsFound() {
        List<String> problems = new ArrayList<>();
        check(Map.of("type", "object", "properties", Map.of("note", Map.of("type", "string"))), "", problems);
        assertThat(problems).containsExactly("the payload is open: add additionalProperties: false");
    }

    /** An event's payload (inside its Envelope), or a work-queue message's whole body. */
    private static Map<?, ?> payload(String type) {
        Map<String, Object> merged = EventSchemas.contract().merged(type);
        return EventSchemas.contract().enveloped(type)
                ? (Map<?, ?>) ((Map<?, ?>) merged.get("properties")).get("payload") : merged;
    }

    private static void check(Map<?, ?> schema, String path, List<String> problems) {
        if (schema.get("properties") instanceof Map<?, ?> properties) {
            if (!Boolean.FALSE.equals(schema.get("additionalProperties"))) {
                problems.add((path.isEmpty() ? "the payload" : "`" + path + "`")
                        + " is open: add additionalProperties: false");
            }
            properties.forEach((name, property) -> {
                String field = path.isEmpty() ? String.valueOf(name) : path + "." + name;
                if (isPrivate(String.valueOf(name))) {
                    problems.add("`" + field + "` looks private or secret: events carry public data only");
                }
                if (property instanceof Map<?, ?> p) {
                    check(p, field, problems);
                }
            });
        }
        if (schema.get("items") instanceof Map<?, ?> items) {
            check(items, path + "[]", problems);
        }
    }

    static boolean isPrivate(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (DENIED_PARTS.stream().anyMatch(lower::contains) || DENIED_WORDS.contains(lower)) {
            return true;
        }
        List<String> words = List.of(name.split("(?<=[a-z0-9])(?=[A-Z])"));
        if (words.stream().map(w -> w.toLowerCase(Locale.ROOT)).anyMatch(DENIED_WORDS::contains)) {
            return true;
        }
        for (int i = 0; i + 1 < words.size(); i++) {                    // two words that make one: api + Key
            if (DENIED_WORDS.contains((words.get(i) + words.get(i + 1)).toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }
}
