package com.sparta.engagement.people;

import java.util.List;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.sparta.contracts.engagement.v1.Relation;
import com.sparta.engagement.friends.FriendStore.Person;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

/**
 * Find people (ENG-02, FR-FR-02): other ACTIVE customers whose username or full name contains the text, capital letters
 * ignored, with my relation to each.
 *
 * <ul>
 *   <li>The text is trimmed and its runs of spaces made one (D213 a: the stored full name has one space); then 3 to 50
 *       characters, counted as a person sees them (code points, D210 a), else FIELD_INVALID text.</li>
 *   <li>%, _ and \ are escaped, so they match themselves.</li>
 *   <li>The WHERE repeats ENG-01's partial trigram indexes' expressions and condition, so the search uses them: never
 *       a vendor, the Super Admin, a suspended or removed customer, or the searcher.</li>
 *   <li>Order: the exact username, then usernames starting with the text, then the better similarity of the username
 *       and the full name (D211 a), then username A–Z. At most engagement.find-people.max-results (20), no paging.</li>
 *   <li>The relation in the same statement (D212 a): the pair row joined on (least, greatest) of the two ids, its
 *       unique key. See {@link #relation}.</li>
 * </ul>
 *
 * <p>The text is never logged: it can be a person's name.
 */
@Repository
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class PeopleSearch {

    /** A person found, with my relation to them. */
    public record Found(Person person, Relation relation) {
    }

    private static final String FULL_NAME = "lower(coalesce(u.first_name, '') || ' ' || coalesce(u.last_name, ''))";

    /**
     * The search. Parameters: me (join), me (join), me (not me), the contains pattern twice, the exact text, the
     * starts-with pattern, the plain text twice (similarity), the limit.
     */
    static final String SEARCH = "SELECT u.user_id, u.username, u.first_name, u.last_name, p.status AS pair_status,"
            + " p.requester_id FROM user_copy u LEFT JOIN friend_pairs p"
            + " ON p.user_lo = least(?::uuid, u.user_id) AND p.user_hi = greatest(?::uuid, u.user_id)"
            + " WHERE u.role = 'CUSTOMER' AND u.status = 'ACTIVE' AND u.user_id <> ?"
            + " AND (lower(u.username) LIKE lower(?) ESCAPE '\\' OR " + FULL_NAME + " LIKE lower(?) ESCAPE '\\')"
            + " ORDER BY lower(u.username) = lower(?) DESC, lower(u.username) LIKE lower(?) ESCAPE '\\' DESC,"
            + " greatest(similarity(lower(u.username), lower(?)), similarity(" + FULL_NAME + ", lower(?))) DESC,"
            + " u.username, u.user_id LIMIT ?";

    private final JdbcTemplate sql;
    private final PeopleSettings settings;

    public PeopleSearch(JdbcTemplate sql, PeopleSettings settings) {
        this.sql = sql;
        this.settings = settings;
    }

    /** The people {@code me} finds with {@code text}. */
    public List<Found> find(UUID me, String text) {
        String t = text(text);
        String like = escape(t);
        return sql.query(SEARCH, (rs, n) -> new Found(
                new Person(rs.getObject("user_id", UUID.class), rs.getString("username"),
                        rs.getString("first_name"), rs.getString("last_name")),
                relation(rs.getString("pair_status"), rs.getObject("requester_id", UUID.class), me)),
                me, me, me, "%" + like + "%", "%" + like + "%", t, like + "%", t, t, settings.maxResults());
    }

    /** The text as searched: trimmed, one space between words, within the limits; else FIELD_INVALID text. */
    String text(String text) {
        String t = text == null ? "" : text.strip().replaceAll("\\s+", " ");
        int chars = t.codePointCount(0, t.length());
        if (chars < settings.minChars() || chars > settings.maxChars()) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "text");
        }
        return t;
    }

    /** %, _ and the escape \ itself matched as themselves in LIKE … ESCAPE '\'. */
    static String escape(String text) {
        return text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    /**
     * My relation from the pair row: none or DECLINED (whoever declined) NONE, so the Add friend button shows; PENDING
     * sent by me REQUEST_SENT, by them REQUEST_RECEIVED; FRIENDS FRIENDS.
     */
    static Relation relation(String pairStatus, UUID requesterId, UUID me) {
        if (pairStatus == null) {
            return Relation.NONE;
        }
        return switch (pairStatus) {
            case "PENDING" -> me.equals(requesterId) ? Relation.REQUEST_SENT : Relation.REQUEST_RECEIVED;
            case "FRIENDS" -> Relation.FRIENDS;
            default -> Relation.NONE;
        };
    }
}
