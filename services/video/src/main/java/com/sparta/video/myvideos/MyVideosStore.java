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
