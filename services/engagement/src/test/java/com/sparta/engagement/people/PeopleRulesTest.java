package com.sparta.engagement.people;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.sparta.contracts.engagement.v1.Relation;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

/** Find people's rules without a database (ENG-02): the text, the wildcard escaping and the relation mapping. */
class PeopleRulesTest {

    static final UUID ME = UUID.fromString("00000000-0000-7000-8000-000000000001");
    static final UUID THEM = UUID.fromString("00000000-0000-7000-8000-000000000002");

    final PeopleSearch search = new PeopleSearch(null, new PeopleSettings(3, 50, 20));

    @Test
    void theTextIsTrimmedWithOneSpaceBetweenWords() {
        assertThat(search.text("  john \t  smith ")).isEqualTo("john smith");
        assertThat(search.text("joh")).isEqualTo("joh");
    }

    @Test
    void tooShortTooLongOrBlankIsFieldInvalid() {
        for (String text : new String[] {"jo", "   ", "", null, "x".repeat(51), "  ab  "}) {
            assertThatThrownBy(() -> search.text(text)).isInstanceOfSatisfying(SpartaException.class, e -> {
                assertThat(e.code()).isEqualTo(ErrorCode.FIELD_INVALID);
                assertThat(e.field()).isEqualTo("text");
            });
        }
        assertThat(search.text("x".repeat(50))).hasSize(50);
        assertThat(search.text(" a   b ")).isEqualTo("a b");   // 3 characters once the spaces are one
    }

    @Test
    void charactersAreCountedAsAPersonSeesThem() {
        String emoji = "😀😀😀";   // 3 characters, 6 Java chars (D210 a)
        assertThat(search.text(emoji)).isEqualTo(emoji);
        assertThatThrownBy(() -> search.text("😀😀")).isInstanceOf(SpartaException.class);
        assertThat(search.text("😀".repeat(50))).isNotEmpty();
        assertThatThrownBy(() -> search.text("😀".repeat(51))).isInstanceOf(SpartaException.class);
    }

    @Test
    void wildcardsAndTheEscapeMatchThemselves() {
        assertThat(PeopleSearch.escape("j%n")).isEqualTo("j\\%n");
        assertThat(PeopleSearch.escape("a_b")).isEqualTo("a\\_b");
        assertThat(PeopleSearch.escape("a\\b%")).isEqualTo("a\\\\b\\%");
        assertThat(PeopleSearch.escape("plain")).isEqualTo("plain");
    }

    @Test
    void theRelationFromThePairRow() {
        assertThat(PeopleSearch.relation(null, null, ME)).isEqualTo(Relation.NONE);
        assertThat(PeopleSearch.relation("PENDING", ME, ME)).isEqualTo(Relation.REQUEST_SENT);
        assertThat(PeopleSearch.relation("PENDING", THEM, ME)).isEqualTo(Relation.REQUEST_RECEIVED);
        assertThat(PeopleSearch.relation("FRIENDS", THEM, ME)).isEqualTo(Relation.FRIENDS);
        assertThat(PeopleSearch.relation("DECLINED", ME, ME)).isEqualTo(Relation.NONE);
        assertThat(PeopleSearch.relation("DECLINED", THEM, ME)).isEqualTo(Relation.NONE);
    }

    @Test
    void theSettingsRefuseBadValues() {
        assertThatThrownBy(() -> new PeopleSettings(0, 50, 20)).hasMessageContaining("min-chars");
        assertThatThrownBy(() -> new PeopleSettings(3, 2, 20)).hasMessageContaining("max-chars");
        assertThatThrownBy(() -> new PeopleSettings(3, 50, 0)).hasMessageContaining("max-results");
        assertThatThrownBy(() -> new PeopleSettings(3, 50, 101)).hasMessageContaining("max-results");
    }
}
