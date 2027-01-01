package com.sparta.engagement.friends;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

/** The Friends page's rules without a database (ENG-05): the search text, the escaping and the page settings. */
class FriendListsRulesTest {

    @Test
    void anEmptySearchIsNoFilter() {
        assertThat(FriendLists.search(null)).isNull();
        assertThat(FriendLists.search("")).isNull();
        assertThat(FriendLists.search("   ")).isNull();
    }

    @Test
    void theSearchIsTrimmedWithOneSpaceAndOneToFiftyCharacters() {
        assertThat(FriendLists.search(" m ")).isEqualTo("m");
        assertThat(FriendLists.search("  mary   jones ")).isEqualTo("mary jones");
        assertThat(FriendLists.search("😀".repeat(50))).isNotNull();   // code points (D220 a)
        assertThatThrownBy(() -> FriendLists.search("x".repeat(51))).isInstanceOfSatisfying(SpartaException.class,
                e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.FIELD_INVALID);
                    assertThat(e.field()).isEqualTo("search");
                });
    }

    @Test
    void wildcardsMatchThemselves() {
        assertThat(FriendLists.escape("m%r_y\\")).isEqualTo("m\\%r\\_y\\\\");
    }

    @Test
    void thePageSettingsMustFit() {
        assertThatThrownBy(() -> new ListSettings(20, 51)).hasMessageContaining("max-page-size");
        assertThatThrownBy(() -> new ListSettings(0, 50)).hasMessageContaining("page-size");
        assertThatThrownBy(() -> new ListSettings(30, 20)).hasMessageContaining("page-size");
        assertThat(new ListSettings(20, 50).maxPageSize()).isEqualTo(50);
    }
}
