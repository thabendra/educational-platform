package com.sparta.video.myvideos;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The SQL of the vendor's list (VID-08, §8.8): their own videos in the four statuses a vendor sees (FR-VL-03, CR-09),
 * newest upload first (videos_vendor_list_idx), and the title search by "contains" ignoring capital letters
 * (videos_title_trgm_idx, D150 a).
 */
@Repository
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class MyVideosStore {

    /** UPLOADING, UPLOAD_ENDED, DELETING and DELETED are never listed (FR-DL-05). */
    static final String LISTED = "status IN ('PREPARING', 'AVAILABLE', 'DELETE_FAILED', 'REJECTED')";
    private static final String TITLE = " AND lower(title) LIKE '%' || lower(?) || '%' ESCAPE '\\'";

    /** The vendor's dashboard (VID-09): the totals and the most-viewed videos, read at one moment. */
    public record Dashboard(long subscribers, int available, int preparing, int deleteFailed, long views, long likes,
            List<Row> top) {
    }

    /** The dashboard's totals (VID-09, D192 a): views and likes of AVAILABLE videos only; the copy's subscribers. */
    private static final String TOTALS = "SELECT count(*) FILTER (WHERE status = 'AVAILABLE') AS available,"
            + " count(*) FILTER (WHERE status = 'PREPARING') AS preparing,"
            + " count(*) FILTER (WHERE status = 'DELETE_FAILED') AS delete_failed,"
            + " coalesce(sum(view_count) FILTER (WHERE status = 'AVAILABLE'), 0) AS views,"
            + " coalesce(sum(like_count) FILTER (WHERE status = 'AVAILABLE'), 0) AS likes,"
            + " coalesce((SELECT subscribers FROM vendor_copy WHERE vendor_id = ?), 0) AS subscribers"
            + " FROM videos WHERE vendor_id = ?";
    /** The most-viewed AVAILABLE videos (videos_top_views_idx), the id breaking ties. */
    private static final String TOP = "SELECT id, title, thumbnail_key, created_at, published_at, status,"
            + " rejected_reason, like_count, view_count, description FROM videos WHERE vendor_id = ?"
            + " AND status = 'AVAILABLE' ORDER BY view_count DESC, id LIMIT ?";

    /** One row of the list. */
    public record Row(UUID id, String title, String thumbnailKey, Instant uploadedAt, Instant publishedAt,
            String status, String rejectedReason, long likeCount, long viewCount, String description) {
    }

    private final JdbcTemplate sql;

    public MyVideosStore(JdbcTemplate sql) {
        this.sql = sql;
    }

    /** How many of the vendor's videos the list has, with the search when it is not null. */
    public int count(UUID vendorId, String search) {
        List<Object> args = args(vendorId, search);
        Integer total = sql.queryForObject("SELECT count(*) FROM videos WHERE vendor_id = ? AND " + LISTED
                + (search == null ? "" : TITLE), Integer.class, args.toArray());
        return total == null ? 0 : total;
    }

    /** One page of the list: newest upload first, the id breaking ties. */
    public List<Row> page(UUID vendorId, String search, int size, long offset) {
        List<Object> args = args(vendorId, search);
        args.add(size);
        args.add(offset);
        return sql.query("SELECT id, title, thumbnail_key, created_at, published_at, status, rejected_reason,"
                + " like_count, view_count, description FROM videos WHERE vendor_id = ? AND " + LISTED
                + (search == null ? "" : TITLE) + " ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?",
                MyVideosStore::row, args.toArray());
    }

    /**
     * The vendor's dashboard (VID-09, FR-VD-01, FR-VD-03, FR-VD-05): the totals, then the {@code top} most-viewed
     * AVAILABLE videos, in one read-only REPEATABLE READ transaction, so the list never disagrees with the totals.
     * A new vendor gets zeros and an empty list.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Dashboard dashboard(UUID vendorId, int top) {
        Dashboard totals = sql.queryForObject(TOTALS, (rs, n) -> new Dashboard(rs.getLong("subscribers"),
                rs.getInt("available"), rs.getInt("preparing"), rs.getInt("delete_failed"), rs.getLong("views"),
                rs.getLong("likes"), List.of()), vendorId, vendorId);
        List<Row> rows = sql.query(TOP, MyVideosStore::row, vendorId, top);
        return new Dashboard(totals.subscribers(), totals.available(), totals.preparing(), totals.deleteFailed(),
                totals.views(), totals.likes(), rows);
    }

    /** Up to {@code max} of the vendor's titles that hold the text, the closest first, then by title (FR-VL-06). */
    public List<String> suggestions(UUID vendorId, String text, int max) {
        return sql.queryForList("SELECT title FROM (SELECT DISTINCT title FROM videos WHERE vendor_id = ? AND "
                + LISTED + TITLE + ") t ORDER BY similarity(lower(title), lower(?)) DESC, title LIMIT ?", String.class,
                vendorId, like(text), text, max);
    }

    private static List<Object> args(UUID vendorId, String search) {
        List<Object> args = new ArrayList<>();
        args.add(vendorId);
        if (search != null) {
            args.add(like(search));
        }
        return args;
    }

    /** The text as a LIKE pattern's middle: %, _ and \ match only themselves. */
    static String like(String text) {
        return text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static Row row(ResultSet rs, int n) throws SQLException {
        return new Row(rs.getObject("id", UUID.class), rs.getString("title"), rs.getString("thumbnail_key"),
                instant(rs.getTimestamp("created_at")), instant(rs.getTimestamp("published_at")),
                rs.getString("status"), rs.getString("rejected_reason"), rs.getLong("like_count"),
                rs.getLong("view_count"), rs.getString("description"));
    }

    private static Instant instant(Timestamp time) {
        return time == null ? null : time.toInstant();
    }
}
