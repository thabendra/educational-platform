package com.sparta.video.views;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The SQL of a view report (VID-12, §5.3, §8.8), run in one transaction by {@link ViewService}: the customer's
 * watch_history row locked, its played time reset, the conditional upsert of views and the video's count
 * (NFR-DI-03: the count and the rows never disagree).
 */
@Repository
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class ViewStore {

    /**
     * The locked history row as the check needs it: the played time that counts ({@code base}: 0 after the
     * retention), its last save (null without a row) and the database's now.
     */
    public record Locked(int base, Instant lastWatchedAt, Instant now) {
    }

    private final JdbcTemplate sql;

    public ViewStore(JdbcTemplate sql) {
        this.sql = sql;
    }

    /** Locks the customer's row (FOR UPDATE), so a save can't slip between the check and the reset. */
    public Locked lock(UUID userId, UUID videoId, int retentionDays) {
        return sql.query("SELECT CASE WHEN last_watched_at > now() - make_interval(days => ?) THEN played_s ELSE 0"
                + " END, last_watched_at, now() FROM watch_history WHERE user_id = ? AND video_id = ? FOR UPDATE",
                (rs, n) -> new Locked(rs.getInt(1), rs.getTimestamp(2).toInstant(), rs.getTimestamp(3).toInstant()),
                retentionDays, userId, videoId).stream().findFirst()
                .orElseGet(() -> new Locked(0, null, sql.queryForObject("SELECT now()", Timestamp.class).toInstant()));
    }

    /** After an accepted report: the next view needs three quarters again (CR-20), also inside the 24 h. */
    public void resetPlayed(UUID userId, UUID videoId) {
        sql.update("UPDATE watch_history SET played_s = 0, version = version + 1 WHERE user_id = ? AND video_id = ?"
                + " AND played_s <> 0", userId, videoId);
    }

    /** True when this report is the window's view: no row yet, or the last one is older than the window. */
    public boolean markCounted(UUID userId, UUID videoId, int windowHours) {
        return !sql.queryForList("INSERT INTO views AS v (user_id, video_id, last_counted_at) VALUES (?, ?, now())"
                + " ON CONFLICT (user_id, video_id) DO UPDATE SET last_counted_at = now()"
                + " WHERE v.last_counted_at < now() - make_interval(hours => ?) RETURNING 1", Integer.class, userId,
                videoId, windowHours).isEmpty();
    }

    /** view_count + 1 while the video is AVAILABLE; 0 rows when it left meanwhile. */
    public int addView(UUID videoId) {
        return sql.update("UPDATE videos SET view_count = view_count + 1, version = version + 1 WHERE id = ?"
                + " AND status = 'AVAILABLE'", videoId);
    }
}
