package com.sparta.platform.conventions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.json.JsonMapper;

/** CON-04: the text rules (AC-6), on their own and inside a Jackson mapper. */
class TextNormalizerTest {

    private static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .addModule(TextNormalizer.module())
            .build();

    record Person(String name, @MultiLine String description, List<String> tags) {
    }

    @Test
    void trimsUnicodeWhiteSpaceAtBothEnds() {
        assertThat(TextNormalizer.normalize("  Ann  ", false)).isEqualTo("Ann");
        assertThat(TextNormalizer.normalize(" Ann  ", false)).as("no-break spaces").isEqualTo("Ann");
        assertThat(TextNormalizer.normalize("　Ann ", false)).as("ideographic and em space").isEqualTo("Ann");
        assertThat(TextNormalizer.normalize("Ann  Lee", false)).as("inside stays").isEqualTo("Ann  Lee");
    }

    @Test
    void normalisesToNfc() {
        String decomposed = "José";   // e + combining acute accent

        assertThat(TextNormalizer.normalize(decomposed, false)).isEqualTo("José").hasSize(4);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "\t\n ", " 　"})
    void emptyAfterTrimmingIsMissing(String text) {
        assertThat(TextNormalizer.normalize(text, false)).isNull();
        assertThat(TextNormalizer.normalize(text, true)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Ann\u0007", "A\tnn", "line 1\nline 2", "A\u0000", "A\u007fB", "A\u0085B"})
    void aControlCharacterInsideIsRefused(String text) {
        assertThatThrownBy(() -> TextNormalizer.normalize(text, false))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("text contains a control character");
    }

    @Test
    void aMultiLineFieldKeepsNewLinesAsBackslashN() {
        assertThat(TextNormalizer.normalize("line 1\r\nline 2\rline 3\nline 4", true))
                .isEqualTo("line 1\nline 2\nline 3\nline 4");
        assertThatThrownBy(() -> TextNormalizer.normalize("a\tb", true)).as("tab is still refused")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TextNormalizer.normalize("a\u0007\nb", true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theMapperCleansEveryStringOfTheBody() {
        Person p = MAPPER.readValue("""
                {"name": "  Ann  ", "description": " one\\r\\ntwo ", "tags": [" a ", "   ", "b"]}""", Person.class);

        assertThat(p.name()).isEqualTo("Ann");
        assertThat(p.description()).isEqualTo("one\ntwo");
        assertThat(p.tags()).containsExactly("a", null, "b");
    }

    @Test
    void aControlCharacterFailsNamingTheFieldButNotTheValue() {
        assertThatThrownBy(() -> MAPPER.readValue("{\"name\": \"  Ann\\u0007  \"}", Person.class))
                .isInstanceOf(MismatchedInputException.class)
                .satisfies(e -> {
                    var path = ((MismatchedInputException) e).getPath();
                    assertThat(path.getLast().getPropertyName()).isEqualTo("name");
                })
                .hasMessageContaining("text contains a control character")
                .message().doesNotContain("Ann");
    }

    @Test
    void newLinesInASingleLineFieldAreRefused() {
        assertThatThrownBy(() -> MAPPER.readValue("{\"name\": \"Ann\\nLee\"}", Person.class))
                .isInstanceOf(MismatchedInputException.class);
    }

    @Test
    void nullAndMissingStayNull() {
        Person p = MAPPER.readValue("{\"name\": null}", Person.class);

        assertThat(p.name()).isNull();
        assertThat(p.description()).isNull();
    }
}
