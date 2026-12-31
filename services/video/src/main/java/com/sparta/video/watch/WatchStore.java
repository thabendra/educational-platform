package com.sparta.video.watch;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** One video for the watch page and stream access (VID-10): its row and its channel from vendor_copy. */
@Repository
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class WatchStore {

    /**
     * A video as the watch page needs it; the ladder as heights, highest first (1080p → 1080). The channel's name is
     * empty and its subscribers 0 when vendor_copy has no row.
     */
    public record Video(UUID id, UUID vendorId, String status, String title, String description, Instant uploadedAt,
            Instant publishedAt, int durationSec, long viewCount, long likeCount, List<Integer> qualities,
            String thumbnailKey, String channelName, long subscribers) {
    }

    private final JdbcTemplate sql;

    public WatchStore(JdbcTemplate sql) {
        this.sql = sql;
    }

    public Optional<Video> find(UUID videoId) {
        return sql.query("SELECT v.id, v.vendor_id, v.status, v.title, v.description, v.created_at, v.published_at,"
                + " v.duration_s, v.view_count, v.like_count, v.ladder, v.thumbnail_key, c.channel_name, c.subscribers"
                + " FROM videos v LEFT JOIN vendor_copy c ON c.vendor_id = v.vendor_id WHERE v.id = ?",
                WatchStore::video, videoId).stream().findFirst();
    }

    private static Video video(ResultSet rs, int n) throws SQLException {
        return new Video(rs.getObject("id", UUID.class), rs.getObject("vendor_id", UUID.class), rs.getString("status"),
                rs.getString("title"), rs.getString("description"), instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("published_at")), rs.getInt("duration_s"), rs.getLong("view_count"),
                rs.getLong("like_count"), heights(rs.getArray("ladder")), rs.getString("thumbnail_key"),
                rs.getString("channel_name") == null ? "" : rs.getString("channel_name"), rs.getLong("subscribers"));
    }

    /** {1080p,720p} → [1080, 720]. */
    static List<Integer> heights(Array ladder) throws SQLException {
        if (ladder == null) {
            return List.of();
        }
        return Arrays.stream((Object[]) ladder.getArray()).map(label -> label.toString().replace("p", ""))
                .map(Integer::valueOf).toList();
    }

    private static Instant instant(Timestamp time) {
        return time == null ? null : time.toInstant();
    }
}
