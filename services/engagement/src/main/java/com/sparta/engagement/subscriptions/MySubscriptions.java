package com.sparta.engagement.subscriptions;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.sparta.engagement.friends.ListPaging;
import com.sparta.platform.conventions.CursorCodec;
import com.sparta.platform.conventions.PageArgs;

/**
 * My subscriptions (ENG-07, FR-SB-01, FR-SB-05): the channels I follow, newest first (created_at, then channel id), on
 * subscriptions_user_created_idx. Engagement gives the ids and dates; GraphQL adds the cards, counts and videos.
 *
 * <ul>
 *   <li>A DELETED channel is left out (ENG-13 also deletes its rows). A channel user_copy lacks stays, listed by id,
 *       and never matches a search (D228 a).</li>
 *   <li>The search by channel name (user_copy.vendor_name), partial, capital letters ignored, and the paging: the rules
 *       of {@link ListPaging}. At most 1,000 rows per person, so the name filter needs no index of its own.</li>
 * </ul>
 */
@Repository
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class MySubscriptions {

    /** One row: the channel and the date subscribed. */
    public record Entry(UUID channelId, Instant subscribedAt) {
    }

    /** A page and, when more follow, the cursor of its last row ("" at the end). */
    public record Page(List<Entry> items, String endCursor, boolean hasNextPage) {
    }

    /** Parameters: me, the search pattern twice (null: none), the after time twice, the after id, limit. */
    static final String LIST = "SELECT s.channel_id, s.created_at FROM subscriptions s"
            + " LEFT JOIN user_copy u ON u.user_id = s.channel_id"
            + " WHERE s.user_id = ? AND u.status IS DISTINCT FROM 'DELETED'"
            + " AND (?::text IS NULL OR lower(u.vendor_name) LIKE lower(?) ESCAPE '\\')"
            + " AND (?::timestamptz IS NULL OR (s.created_at, s.channel_id) < (?::timestamptz, ?::uuid))"
            + " ORDER BY s.created_at DESC, s.channel_id DESC LIMIT ?";

    private final JdbcTemplate sql;
    private final ListPaging paging;

    public MySubscriptions(JdbcTemplate sql, ListPaging paging) {
        this.sql = sql;
        this.paging = paging;
    }

    /** My channels, newest subscription first; {@code first} 0 is the default, {@code after} "" the start. */
    public Page list(UUID me, String search, int first, String after) {
        String text = ListPaging.search(search);
        PageArgs.CursorPage page = paging.page(first, after);
        String filter = CursorCodec.filterHash("subscriptions", text);
        ListPaging.Position from = paging.position(page.after(), filter);
        String pattern = ListPaging.pattern(text);
        List<Entry> rows = sql.query(LIST, MySubscriptions::entry, me, pattern, pattern, from.at(), from.at(),
                from.id(), page.fetchSize());
        boolean more = rows.size() > page.first();
        List<Entry> shown = more ? rows.subList(0, page.first()) : rows;
        String end = more ? paging.cursor(shown.getLast().subscribedAt(), shown.getLast().channelId(), filter) : "";
        return new Page(List.copyOf(shown), end, more);
    }

    private static Entry entry(ResultSet rs, int n) throws SQLException {
        return new Entry(rs.getObject("channel_id", UUID.class),
                rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }
}
