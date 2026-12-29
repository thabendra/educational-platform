package com.sparta.account.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import org.junit.jupiter.api.Test;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

/** The search box's text rules and its LIKE escaping (ACC-13 FR-CM-02, AC-6). */
class SearchTextTest {

    @Test
    void cleanedByConFourRules_emptyIsAll() {
        assertThat(SearchText.clean("  joh ")).isEqualTo("joh");
        assertThat(SearchText.clean("\u00a0Re\u0301n")).isEqualTo("R\u00e9n");
        assertThat(SearchText.clean("")).isNull();
        assertThat(SearchText.clean("   ")).isNull();
        assertThat(SearchText.clean(null)).isNull();
    }

    @Test
    void atMostOneHundredCharacters_countedAsCharacters() {
        assertThat(SearchText.clean("a".repeat(100))).hasSize(100);
        assertThat(SearchText.clean("😀".repeat(100))).hasSize(200);   // 100 characters
        assertInvalid("a".repeat(101));
        assertInvalid("😀".repeat(101));
    }

    @Test
    void aControlCharacterIsRefused() {
        assertInvalid("jo\th");
        assertInvalid("jo\nh");
    }

    @Test
    void wildcardsAndTheEscapeMatchThemselves() {
        assertThat(SearchText.contains("joh")).isEqualTo("%joh%");
        assertThat(SearchText.contains("%")).isEqualTo("%\\%%");
        assertThat(SearchText.contains("a_b")).isEqualTo("%a\\_b%");
        assertThat(SearchText.contains("c:\\x")).isEqualTo("%c:\\\\x%");
        assertThat(SearchText.contains("100%_off")).isEqualTo("%100\\%\\_off%");
    }

    private static void assertInvalid(String text) {
        SpartaException e = catchThrowableOfType(SpartaException.class, () -> SearchText.clean(text));
        assertThat(e.code()).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(e.field()).isEqualTo("search");
    }
}
