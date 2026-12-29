package com.sparta.account.feedback;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.boot.context.properties.ConfigurationProperties;

import com.sparta.contracts.account.v1.FeedbackCategory;
import com.sparta.contracts.account.v1.FeedbackPriority;
import com.sparta.contracts.account.v1.FeedbackSeverity;

/**
 * The feedback settings of contracts/config/config-catalogue.yaml (account.feedback.*, ACC-19, FR-FB-01, FR-FB-03,
 * CR-15). No value is written here: defaults come from the catalogue, environment variables override them. A missing
 * or wrong value stops start-up with a message naming the setting (decision D74 a).
 *
 * <ul>
 *   <li>per-day: at least 1.</li>
 *   <li>title-length, description-length: "min-max" inside the table's checks (5–100, 20–2000, V11), so a setting
 *       can only narrow them.</li>
 *   <li>The four lists: not empty, no repeats, and every name one of the proto's (UPLOAD is CATEGORY_UPLOAD, LOW is
 *       SEVERITY_LOW, NICE_TO_HAVE is PRIORITY_NICE_TO_HAVE): a name the gRPC request can't carry is no use.</li>
 * </ul>
 *
 * @param perDay                items a customer may send in any 24 hours
 * @param titleLength           the title's length in characters, "min-max"
 * @param descriptionLength     the description's length in characters, "min-max"
 * @param problemCategories     the categories of a PROBLEM
 * @param improvementCategories the categories of an IMPROVEMENT
 * @param severities            a problem's severities
 * @param priorities            an improvement's priorities
 */
@ConfigurationProperties("sparta.account.feedback")
public record AccountFeedbackProperties(Integer perDay, String titleLength, String descriptionLength,
        List<String> problemCategories, List<String> improvementCategories, List<String> severities,
        List<String> priorities) {

    /** feedback_title_ck and feedback_description_ck of V11. */
    static final Range TITLE_COLUMN = new Range(5, 100);
    static final Range DESCRIPTION_COLUMN = new Range(20, 2000);

    static final String CATEGORY = "CATEGORY_";
    static final String SEVERITY = "SEVERITY_";
    static final String PRIORITY = "PRIORITY_";

    private static final Pattern RANGE = Pattern.compile("(\\d{1,9})-(\\d{1,9})");

    /** A length from min to max, both included. */
    public record Range(int min, int max) {

        public boolean contains(int length) {
            return length >= min && length <= max;
        }
    }

    public AccountFeedbackProperties {
        if (perDay == null || perDay < 1) {
            throw new IllegalArgumentException("setting sparta.account.feedback.per-day must be at least 1, not "
                    + perDay);
        }
        range("title-length", titleLength, TITLE_COLUMN);
        range("description-length", descriptionLength, DESCRIPTION_COLUMN);
        problemCategories = names("problem-categories", problemCategories, CATEGORY, categoryNames());
        improvementCategories = names("improvement-categories", improvementCategories, CATEGORY, categoryNames());
        severities = names("severities", severities, SEVERITY, enumNames(FeedbackSeverity.values(), SEVERITY));
        priorities = names("priorities", priorities, PRIORITY, enumNames(FeedbackPriority.values(), PRIORITY));
    }

    /** The title's length, from title-length. */
    public Range title() {
        return range("title-length", titleLength, TITLE_COLUMN);
    }

    /** The description's length, from description-length. */
    public Range description() {
        return range("description-length", descriptionLength, DESCRIPTION_COLUMN);
    }

    /** The proto's category names without CATEGORY_ (UPLOAD, NEW_FEATURE, ...). */
    static Set<String> categoryNames() {
        return enumNames(FeedbackCategory.values(), CATEGORY);
    }

    /** The names of a proto enum without its prefix, leaving out _UNSPECIFIED and UNRECOGNIZED. */
    static Set<String> enumNames(Enum<?>[] values, String prefix) {
        Set<String> names = new HashSet<>();
        for (Enum<?> value : values) {
            if (value.name().startsWith(prefix)) {
                names.add(value.name().substring(prefix.length()));
            }
        }
        return names;
    }

    private static Range range(String key, String text, Range column) {
        Matcher m = text == null ? null : RANGE.matcher(text.strip());
        if (m == null || !m.matches()) {
            throw new IllegalArgumentException("setting sparta.account.feedback." + key + " must be min-max, such as "
                    + column.min() + "-" + column.max() + ", not " + text);
        }
        Range range = new Range(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)));
        if (range.min() < column.min() || range.max() > column.max() || range.min() > range.max()) {
            throw new IllegalArgumentException("setting sparta.account.feedback." + key + " must be inside "
                    + column.min() + "-" + column.max() + " (the table's check), with min ≤ max, not " + text);
        }
        return range;
    }

    private static List<String> names(String key, List<String> names, String prefix, Set<String> known) {
        if (names == null || names.isEmpty()) {
            throw new IllegalArgumentException("setting sparta.account.feedback." + key + " must list at least one");
        }
        List<String> clean = names.stream().map(name -> name == null ? "" : name.strip()).toList();
        for (String name : clean) {
            if (!known.contains(name)) {
                throw new IllegalArgumentException("setting sparta.account.feedback." + key + ": " + name
                        + " is not one of the proto's (" + prefix + "..., account.proto)");
            }
        }
        if (new HashSet<>(clean).size() != clean.size()) {
            throw new IllegalArgumentException("setting sparta.account.feedback." + key + " lists a name twice");
        }
        return clean;
    }
}
