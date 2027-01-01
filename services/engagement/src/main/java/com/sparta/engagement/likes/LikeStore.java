package com.sparta.engagement.likes;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The SQL of the likes (ENG-09, §5.13, §8.9): the video's copy row read FOR SHARE, the like row, the video's
 * video_counters and its count_dirty mark. The caller's transaction holds it all. Every change locks in one order, the
 * copy row (likes only), then the like row, then the counter, so none waits in a cycle.
 */
@Repository
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class LikeStore {

    static final String AVAILABLE = "AVAILABLE";

    /** One video's state for one viewer; likedByMe false when the viewer is null (not a customer). */
    public record State(UUID videoId, boolean likedByMe, long likes) {
    }

    /**
     * The copy row, shared-locked until the like commits (NFR-DI-08): marking it DELETED (video.deleted, ENG-01, then
     * ENG-13's clean-up) needs a row lock, so it waits for a like in flight, and a like after it reads DELETED.
     */
    private static final String STATUS = "SELECT status FROM video_copy WHERE video_id = ? FOR SHARE";
    /**
     * Like on the key: a new row, or an unliked one liked again. Within the Undo window (the database's clock, D234 a)
     * liked_at stays, else it is now. A row already liked changes nothing (no row returned). fresh tells a new or
     * fresh like (liked_at = the transaction's now()) from an Undo (D235 a).
     */
    private static final String LIKE = "INSERT INTO likes (user_id, video_id) VALUES (?, ?)"
            + " ON CONFLICT (user_id, video_id) DO UPDATE SET liked_at = CASE"
            + " WHEN likes.unliked_at > now() - ? * interval '1 second' THEN likes.liked_at ELSE now() END,"
            + " unliked_at = NULL WHERE likes.unliked_at IS NOT NULL RETURNING liked_at = now() AS fresh";
    private static final String UNLIKE = "UPDATE likes SET unliked_at = now()"
            + " WHERE user_id = ? AND video_id = ? AND unliked_at IS NULL";
    private static final String COUNTER_UP = "INSERT INTO video_counters (video_id, likes, version) VALUES (?, 1, 1)"
            + " ON CONFLICT (video_id) DO UPDATE"
            + " SET likes = video_counters.likes + 1, version = video_counters.version + 1 RETURNING likes";
    /** Never below 0; the version moves anyway, so the next totals (ENG-11) carry the true count. */
    private static final String COUNTER_DOWN = "UPDATE video_counters SET likes = GREATEST(likes - 1, 0),"
            + " version = version + 1 WHERE video_id = ? RETURNING likes";
    private static final String MARK_DIRTY = "INSERT INTO count_dirty (item_type, item_id) VALUES ('VIDEO', ?)"
            + " ON CONFLICT (item_type, item_id) DO NOTHING";
    private static final String COUNT = "SELECT likes FROM video_counters WHERE video_id = ?";
    /** One state per id given, in its order; unknown videos false and 0 (D238 a). */
    private static final String STATES = "SELECT i.id, (l.user_id IS NOT NULL) AS mine,"
            + " COALESCE(c.likes, 0) AS likes FROM unnest(?::uuid[]) WITH ORDINALITY AS i(id, n)"
            + " LEFT JOIN likes l ON l.user_id = ?::uuid AND l.video_id = i.id AND l.unliked_at IS NULL"
            + " LEFT JOIN video_counters c ON c.video_id = i.id ORDER BY i.n";

    private final JdbcTemplate sql;

    public LikeStore(JdbcTemplate sql) {
        this.sql = sql;
    }

    /** Whether the video is AVAILABLE in the copy, its row shared-locked for the rest of the transaction. */
    public boolean lockAvailable(UUID videoId) {
        return sql.queryForList(STATUS, String.class, videoId).stream().findFirst().filter(AVAILABLE::equals)
                .isPresent();
    }

    /** Empty for a repeat (already liked); else whether it is a fresh like (true) or an Undo (false). */
    public Optional<Boolean> like(UUID userId, UUID videoId, int undoSec) {
        return sql.queryForList(LIKE, Boolean.class, userId, videoId, undoSec).stream().findFirst();
    }

    /** Whether a like went (false for a repeat). */
    public boolean unlike(UUID userId, UUID videoId) {
        return sql.update(UNLIKE, userId, videoId) == 1;
    }

    /** The video's total after one more, with its version + 1 and the dirty mark. */
    public long counterUp(UUID videoId) {
        Long likes = sql.queryForObject(COUNTER_UP, Long.class, videoId);
        sql.update(MARK_DIRTY, videoId);
        return likes == null ? 0 : likes;
    }

    /** The video's total after one fewer, with its version + 1 and the dirty mark. */
    public long counterDown(UUID videoId) {
        List<Long> likes = sql.queryForList(COUNTER_DOWN, Long.class, videoId);
        sql.update(MARK_DIRTY, videoId);
        return likes.isEmpty() ? 0 : likes.getFirst();
    }

    /** The video's total now; 0 without a row. */
    public long count(UUID videoId) {
        return sql.queryForList(COUNT, Long.class, videoId).stream().findFirst().orElse(0L);
    }

    /** The states of the videos for the viewer (null: not a customer, never liked). */
    public List<State> states(UUID viewer, List<UUID> videoIds) {
        return sql.query(STATES, (rs, n) -> new State(rs.getObject("id", UUID.class), rs.getBoolean("mine"),
                rs.getLong("likes")), videoIds.toArray(UUID[]::new), viewer);
    }
}
