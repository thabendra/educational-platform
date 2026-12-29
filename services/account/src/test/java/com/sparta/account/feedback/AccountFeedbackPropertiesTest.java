package com.sparta.account.feedback;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.sparta.account.feedback.AccountFeedbackProperties.Range;
import com.sparta.contracts.account.v1.FeedbackPriority;
import com.sparta.contracts.account.v1.FeedbackSeverity;

/**
 * account.feedback.*: per-day at least 1; the lengths "min-max" inside the table's checks; the four lists not empty,
 * without repeats, and only the proto's names (decision D74 a). Else start-up stops naming the setting.
 */
class AccountFeedbackPropertiesTest {

    static final List<String> PROBLEMS = List.of("VIDEO_PLAYBACK", "UPLOAD", "ACCOUNT_LOGIN", "CHAT_GROUPS",
            "DOUBTS_ANSWERS", "NOTIFICATIONS", "SEARCH_HOME", "PERFORMANCE", "OTHER");
    static final List<String> IMPROVEMENTS = List.of("NEW_FEATURE", "VIDEOS_LEARNING", "SOCIAL", "DESIGN_USABILITY",
            "PERFORMANCE", "OTHER");
    static final List<String> SEVERITIES = List.of("LOW", "MEDIUM", "HIGH", "CRITICAL");
    static final List<String> PRIORITIES = List.of("NICE_TO_HAVE", "IMPORTANT", "ESSENTIAL");

    @Test
    void theCataloguesDefaultsAreKeptAndTheLengthsRead() {
        AccountFeedbackProperties settings = settings(5, "5-100", "20-2000");

        assertThat(settings.title()).isEqualTo(new Range(5, 100));
        assertThat(settings.description()).isEqualTo(new Range(20, 2000));
        assertThat(settings.problemCategories()).isEqualTo(PROBLEMS);
        assertThat(settings.title().contains(5)).isTrue();
        assertThat(settings.title().contains(101)).isFalse();
    }

    @Test
    void aNarrowerLengthIsKeptAndSpacesAreTrimmed() {
        AccountFeedbackProperties settings = settings(1, " 10-80 ", "20-20");

        assertThat(settings.title()).isEqualTo(new Range(10, 80));
        assertThat(settings.description()).isEqualTo(new Range(20, 20));
    }

    @Test
    void aWrongPerDayIsNamed() {
        for (Integer perDay : new Integer[] {null, 0, -1}) {
            assertThatThrownBy(() -> settings(perDay, "5-100", "20-2000"))
                    .hasMessageContaining("sparta.account.feedback.per-day");
        }
    }

    @Test
    void aLengthOutsideTheTablesCheckOrNotMinMaxIsNamed() {
        for (String title : new String[] {null, "", "100", "4-100", "5-101", "50-10", "a-b", "5..100"}) {
            assertThatThrownBy(() -> settings(5, title, "20-2000"))
                    .hasMessageContaining("sparta.account.feedback.title-length");
        }
        for (String description : new String[] {"19-2000", "20-2001"}) {
            assertThatThrownBy(() -> settings(5, "5-100", description))
                    .hasMessageContaining("sparta.account.feedback.description-length");
        }
    }

    @Test
    void anEmptyListANameTwiceOrANameTheProtoDoesNotHaveIsNamed() {
        assertThatThrownBy(() -> new AccountFeedbackProperties(5, "5-100", "20-2000", List.of(), IMPROVEMENTS,
                SEVERITIES, PRIORITIES)).hasMessageContaining("sparta.account.feedback.problem-categories");
        assertThatThrownBy(() -> new AccountFeedbackProperties(5, "5-100", "20-2000", PROBLEMS, null, SEVERITIES,
                PRIORITIES)).hasMessageContaining("sparta.account.feedback.improvement-categories");
        assertThatThrownBy(() -> new AccountFeedbackProperties(5, "5-100", "20-2000", PROBLEMS, IMPROVEMENTS,
                List.of("LOW", "LOW"), PRIORITIES)).hasMessageContaining("sparta.account.feedback.severities");
        assertThatThrownBy(() -> new AccountFeedbackProperties(5, "5-100", "20-2000", PROBLEMS, IMPROVEMENTS,
                SEVERITIES, List.of("URGENT"))).hasMessageContaining("sparta.account.feedback.priorities")
                .hasMessageContaining("URGENT");
        assertThatThrownBy(() -> new AccountFeedbackProperties(5, "5-100", "20-2000", List.of("CATEGORY_UPLOAD"),
                IMPROVEMENTS, SEVERITIES, PRIORITIES)).hasMessageContaining("problem-categories");   // no prefix
        assertThatThrownBy(() -> new AccountFeedbackProperties(5, "5-100", "20-2000", PROBLEMS, IMPROVEMENTS,
                List.of("UNSPECIFIED"), PRIORITIES)).hasMessageContaining("severities");
    }

    @Test
    void theNamesAreTrimmed() {
        List<String> padded = new ArrayList<>(SEVERITIES);
        padded.set(0, " LOW ");

        assertThat(new AccountFeedbackProperties(5, "5-100", "20-2000", PROBLEMS, IMPROVEMENTS, padded, PRIORITIES)
                .severities()).first().isEqualTo("LOW");
    }

    /** The spec's contract test: the CR-15 lists are exactly the proto's enums (the UNSPECIFIED value left out). */
    @Test
    void theCr15ListsAreExactlyTheProtosEnums() {
        List<String> categories = new ArrayList<>(PROBLEMS);
        categories.addAll(IMPROVEMENTS);

        assertThat(AccountFeedbackProperties.categoryNames()).containsExactlyInAnyOrderElementsOf(
                categories.stream().distinct().toList());
        assertThat(AccountFeedbackProperties.enumNames(FeedbackSeverity.values(), AccountFeedbackProperties.SEVERITY))
                .containsExactlyInAnyOrderElementsOf(SEVERITIES);
        assertThat(AccountFeedbackProperties.enumNames(FeedbackPriority.values(), AccountFeedbackProperties.PRIORITY))
                .containsExactlyInAnyOrderElementsOf(PRIORITIES);
    }

    static AccountFeedbackProperties settings(Integer perDay, String title, String description) {
        return new AccountFeedbackProperties(perDay, title, description, PROBLEMS, IMPROVEMENTS, SEVERITIES,
                PRIORITIES);
    }
}
