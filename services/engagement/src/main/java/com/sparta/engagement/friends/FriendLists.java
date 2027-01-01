package com.sparta.engagement.friends;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.sparta.engagement.friends.FriendStore.Person;
import com.sparta.platform.conventions.CursorCodec;
import com.sparta.platform.conventions.PageArgs;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

/**
 * The Friends page's lists (ENG-05, FR-FR-01, FR-FR-06, CR-07): my friends, newest friendship first, searchable; and
 * my requests, Received (they asked) or Sent (I asked), newest first.
 *
 * <ul>
 *   <li>Both sides of the pair: a UNION ALL of the (user_lo, status) and (user_hi, status) indexes, then the other
 *       person's card from user_copy. A LEFT JOIN: someone the copy lacks is listed with the id only and never
 *       matches a search (D221 a). A suspended friend or requester stays listed (CR-07).</li>
 *   <li>The search (friends only): trimmed, one space between words, 1 to 50 characters as a person sees them, empty
 *       means none (D220 a); partial on the username or the full name, capital letters ignored, wildcards escaped.
 *       At most 500 friends, so it filters the joined rows without an index of its own. Never logged.</li>
 *   <li>Paging: first 0 is engagement.list.page-size (20), more than engagement.list.max-page-size (50) is
 *       FIELD_INVALID first (D218 a); a signed cursor of (time, pair id) made for the list and its filter, so an
 *       edited one or another filter's is INVALID_CURSOR (CON-04).</li>
 * </ul>
 */
@Repository
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class FriendLists {

    /** The longest search text (FR-FR-06). */
    static final int SEARCH_MAX_CHARS = 50;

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
    private final CursorCodec cursors;
    private final ListSettings settings;

    public FriendLists(JdbcTemplate sql, CursorCodec cursors, ListSettings settings) {
        this.sql = sql;
        this.cursors = cursors;
        this.settings = settings;
    }

    /** My friends, newest friendship first; {@code first} 0 is the default, {@code after} "" the start. */
    public Page friends(UUID me, String search, int first, String after) {
        String text = search(search);
        PageArgs.CursorPage page = page(first, after);
        String filter = CursorCodec.filterHash("friends", text);
        Position from = position(page.after(), filter);
        String pattern = text == null ? null : "%" + escape(text) + "%";
        List<Item> rows = sql.query(FRIENDS, FriendLists::item, me, me, pattern, pattern, pattern, from.at(),
                from.at(), from.id(), page.fetchSize());
        return page(rows, page.first(), filter);
    }

    /** My requests of one direction, newest first. */
    public Page requests(UUID me, boolean received, int first, String after) {
        PageArgs.CursorPage page = page(first, after);
        String filter = CursorCodec.filterHash("requests", received);
        Position from = position(page.after(), filter);
        List<Item> rows = sql.query(REQUESTS, FriendLists::item, me, me, me, received, from.at(), from.at(),
                from.id(), page.fetchSize());
        return page(rows, page.first(), filter);
    }

    /** The search as filtered: trimmed, one space between words, 1–50 characters; null when there is none. */
    static String search(String search) {
        String text = search == null ? "" : search.strip().replaceAll("\\s+", " ");
        if (text.isEmpty()) {
            return null;
        }
        if (text.codePointCount(0, text.length()) > SEARCH_MAX_CHARS) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "search");
        }
        return text;
    }

    /** %, _ and the escape \ itself matched as themselves in LIKE … ESCAPE '\' (the same rule as Find people). */
    static String escape(String text) {
        return text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private PageArgs.CursorPage page(int first, String after) {
        if (first > settings.maxPageSize()) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "first");   // not capped (D218 a)
        }
        return PageArgs.cursor(first == 0 ? null : first, after == null || after.isEmpty() ? null : after,
                settings.pageSize(), settings.maxPageSize());
    }

    private Page page(List<Item> rows, int first, String filter) {
        boolean more = rows.size() > first;
        List<Item> shown = more ? rows.subList(0, first) : rows;
        String end = more ? cursors.encode(List.of(shown.getLast().at().toString()),
                shown.getLast().pairId().toString(), filter) : "";
        return new Page(List.copyOf(shown), end, more);
    }

    /** Where a page starts: nulls for the first page. */
    private record Position(OffsetDateTime at, UUID id) {
    }

    private Position position(String cursor, String filter) {
        if (cursor == null) {
            return new Position(null, null);
        }
        CursorCodec.Position position = cursors.decode(cursor, filter);
        try {
            return new Position(Instant.parse(position.sortValues().getFirst()).atOffset(ZoneOffset.UTC),
                    UUID.fromString(position.lastId()));
        } catch (DateTimeParseException | IllegalArgumentException | NoSuchElementException e) {
            throw new SpartaException(ErrorCode.INVALID_CURSOR, "after");   // signed, but not one of these lists
        }
    }

    private static Item item(ResultSet rs, int n) throws SQLException {
        return new Item(new Person(rs.getObject("other", UUID.class), rs.getString("username"),
                rs.getString("first_name"), rs.getString("last_name")),
                rs.getObject("at", OffsetDateTime.class).toInstant(), rs.getObject("id", UUID.class));
    }
}
