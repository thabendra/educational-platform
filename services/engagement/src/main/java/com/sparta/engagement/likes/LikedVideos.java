package com.sparta.engagement.likes;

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
 * The Liked videos list (ENG-10, FR-LK-01, FR-LK-03 to FR-LK-07): my current likes of AVAILABLE videos, newest like
 * first (liked_at, then video id) on likes_user_liked_idx. Engagement gives the ids and dates; GraphQL builds the cards
 * from Video, leaving out one Video can't return.
 *
 * <ul>
 *   <li>A DELETED video never shows (the AVAILABLE join; ENG-13 also deletes its likes); a suspended vendor's videos
 *       stay AVAILABLE, so they stay (E-4); likes never expire. An undone like keeps its place (ENG-09).</li>
 *   <li>The search on the title or the channel name, partial, capital letters ignored: {@link ListPaging}'s rules
 *       (D240 a). The expressions are those of video_copy's trigram indexes (lower(title), lower(channel_name), status
 *       AVAILABLE), so PostgreSQL may use them; with a few hundred likes it walks the likes instead. Never logged.</li>
 *   <li>Paging: first 0 is engagement.liked.page-size (12), the most engagement.list.max-page-size (50), a signed
 *       cursor of (liked_at, video id) for this list and its search (D239 a, D241 a).</li>
 * </ul>
 * Only the viewer's own likes: there is no way to ask for someone else's (FR-LK-07, NFR-PR-03).
 */
@Repository
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class LikedVideos {

    /** One row: the video and when I liked it. */
    public record Entry(UUID videoId, Instant likedAt) {
    }

    /** A page and, when more follow, the cursor of its last row ("" at the end). */
    public record Page(List<Entry> items, String endCursor, boolean hasNextPage) {
    }

    /** Parameters: me, the search pattern three times (null: none), the after time twice, the after id, limit. */
    static final String LIST = "SELECT l.video_id, l.liked_at FROM likes l"
            + " JOIN video_copy v ON v.video_id = l.video_id AND v.status = 'AVAILABLE'"
            + " WHERE l.user_id = ? AND l.unliked_at IS NULL"
            + " AND (?::text IS NULL OR lower(v.title) LIKE lower(?) ESCAPE '\\'"
            + " OR lower(v.channel_name) LIKE lower(?) ESCAPE '\\')"
            + " AND (?::timestamptz IS NULL OR (l.liked_at, l.video_id) < (?::timestamptz, ?::uuid))"
            + " ORDER BY l.liked_at DESC, l.video_id DESC LIMIT ?";

    private final JdbcTemplate sql;
    private final ListPaging paging;
    private final int pageSize;

    public LikedVideos(JdbcTemplate sql, ListPaging paging, LikedSettings settings) {
        this.sql = sql;
        this.paging = paging;
        this.pageSize = settings.pageSize();
    }

    /** My liked videos, newest like first; {@code first} 0 is the default, {@code after} "" the start. */
    public Page list(UUID me, String search, int first, String after) {
        String text = ListPaging.search(search);
        PageArgs.CursorPage page = paging.page(first, after, pageSize);
        String filter = CursorCodec.filterHash("liked", text);
        ListPaging.Position from = paging.position(page.after(), filter);
        String pattern = ListPaging.pattern(text);
        List<Entry> rows = sql.query(LIST, LikedVideos::entry, me, pattern, pattern, pattern, from.at(), from.at(),
                from.id(), page.fetchSize());
        boolean more = rows.size() > page.first();
        List<Entry> shown = more ? rows.subList(0, page.first()) : rows;
        String end = more ? paging.cursor(shown.getLast().likedAt(), shown.getLast().videoId(), filter) : "";
        return new Page(List.copyOf(shown), end, more);
    }

    private static Entry entry(ResultSet rs, int n) throws SQLException {
        return new Entry(rs.getObject("video_id", UUID.class),
                rs.getObject("liked_at", OffsetDateTime.class).toInstant());
    }
}
