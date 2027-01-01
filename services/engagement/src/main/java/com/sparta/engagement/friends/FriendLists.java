package com.sparta.engagement.friends;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.sparta.engagement.friends.FriendStore.Person;
import com.sparta.platform.conventions.CursorCodec;
import com.sparta.platform.conventions.PageArgs;

/**
 * The Friends page's lists (ENG-05, FR-FR-01, FR-FR-06, CR-07): my friends, newest friendship first, searchable; and
 * my requests, Received (they asked) or Sent (I asked), newest first.
 *
 * <ul>
 *   <li>Both sides of the pair: a UNION ALL of the (user_lo, status) and (user_hi, status) indexes, then the other
 *       person's card from user_copy. A LEFT JOIN: someone the copy lacks is listed with the id only and never
 *       matches a search (D221 a). A suspended friend or requester stays listed (CR-07).</li>
 *   <li>The search (friends only), by {@link ListPaging}'s rules: partial on the username or the full name, capital
 *       letters ignored. At most 500 friends, so it filters the joined rows without an index of its own.</li>
 *   <li>Paging by {@link ListPaging}: a signed cursor of (time, pair id) made for the list and its filter.</li>
 * </ul>
 */
@Repository
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class FriendLists {

    /** One row of a list: the other person, the time it is sorted by, and the pair it comes from. */
    public record Item(Person person, Instant at, UUID pairId) {
    }

    /** A page and, when more follow, the cursor of its last item ("" at the end). */
    public record Page(List<Item> items, String endCursor, boolean hasNextPage) {
    }

    private static final String FULL_NAME = "lower(coalesce(u.first_name, '') || ' ' || coalesce(u.last_name, ''))";
    private static final String AFTER = " AND (?::timestamptz IS NULL OR (p.at, p.id) < (?::timestamptz, ?::uuid))";
    private static final String PAGE = " ORDER BY p.at DESC, p.id DESC LIMIT ?";
    private static final String CARD = "SELECT p.id, p.other, p.at, u.username, u.first_name, u.last_name FROM (";

    /** Parameters: me, me, the search pattern three times (null: none), the after time twice, the after id, limit. */
    static final String FRIENDS = CARD
            + "SELECT id, user_hi AS other, friends_since AS at FROM friend_pairs WHERE user_lo = ? AND status = 'FRIENDS'"
            + " UNION ALL SELECT id, user_lo, friends_since FROM friend_pairs WHERE user_hi = ? AND status = 'FRIENDS'"
            + ") p LEFT JOIN user_copy u ON u.user_id = p.other"
            + " WHERE (?::text IS NULL OR lower(u.username) LIKE lower(?) ESCAPE '\\'"
            + " OR " + FULL_NAME + " LIKE lower(?) ESCAPE '\\')"
            + AFTER + PAGE;

    /** Parameters: me, me, me, received (true: requester_id ≠ me), the after time twice, the after id, limit. */
    static final String REQUESTS = CARD
            + "SELECT id, user_hi AS other, requested_at AS at, requester_id FROM friend_pairs"
            + " WHERE user_lo = ? AND status = 'PENDING'"
            + " UNION ALL SELECT id, user_lo, requested_at, requester_id FROM friend_pairs"
            + " WHERE user_hi = ? AND status = 'PENDING'"
            + ") p LEFT JOIN user_copy u ON u.user_id = p.other WHERE (p.requester_id <> ?::uuid) = ?::boolean"
            + AFTER + PAGE;

    private final JdbcTemplate sql;
    private final ListPaging paging;

    public FriendLists(JdbcTemplate sql, ListPaging paging) {
        this.sql = sql;
        this.paging = paging;
    }

    /** My friends, newest friendship first; {@code first} 0 is the default, {@code after} "" the start. */
    public Page friends(UUID me, String search, int first, String after) {
        String text = ListPaging.search(search);
        PageArgs.CursorPage page = paging.page(first, after);
        String filter = CursorCodec.filterHash("friends", text);
        ListPaging.Position from = paging.position(page.after(), filter);
        String pattern = ListPaging.pattern(text);
        List<Item> rows = sql.query(FRIENDS, FriendLists::item, me, me, pattern, pattern, pattern, from.at(),
                from.at(), from.id(), page.fetchSize());
        return page(rows, page.first(), filter);
    }

    /** My requests of one direction, newest first. */
    public Page requests(UUID me, boolean received, int first, String after) {
        PageArgs.CursorPage page = paging.page(first, after);
        String filter = CursorCodec.filterHash("requests", received);
        ListPaging.Position from = paging.position(page.after(), filter);
        List<Item> rows = sql.query(REQUESTS, FriendLists::item, me, me, me, received, from.at(), from.at(),
                from.id(), page.fetchSize());
        return page(rows, page.first(), filter);
    }

    private Page page(List<Item> rows, int first, String filter) {
        boolean more = rows.size() > first;
        List<Item> shown = more ? rows.subList(0, first) : rows;
        String end = more ? paging.cursor(shown.getLast().at(), shown.getLast().pairId(), filter) : "";
        return new Page(List.copyOf(shown), end, more);
    }

    private static Item item(ResultSet rs, int n) throws SQLException {
        return new Item(new Person(rs.getObject("other", UUID.class), rs.getString("username"),
                rs.getString("first_name"), rs.getString("last_name")),
                rs.getObject("at", OffsetDateTime.class).toInstant(), rs.getObject("id", UUID.class));
    }
}
