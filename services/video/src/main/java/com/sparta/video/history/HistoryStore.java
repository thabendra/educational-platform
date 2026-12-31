package com.sparta.video.history;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The SQL of watch_history (VID-11, §8.8, §5.3): one upsert per save, the resume read, the History list and the
 * removals.
 *
 * <p>The played time (FR-RS-07, CR-20) on a save: {@code GREATEST(base, LEAST(sent, base + allowed))}, where base is the
 * row's played_s (0 when its last save is older than the retention), and allowed the seconds since the later of the
 * stream's first access (stream_start, VID-10) and the row's last save. No stream_start: allowed is 0, the total
 * stays, the position is still saved. An ended save sets it to 0. Sending the total makes a repeated save harmless: the
 * first moved last_watched_at, so the second allows about nothing.
 */
@Repository
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class HistoryStore {

    static final int CLEAR_BATCH = 1000;

    /** A save: {@code streamStart} null when Redis had none (or was down). */
    public record Save(UUID userId, UUID videoId, int positionSec, int playedSec, boolean ended, Instant streamStart) {
    }

    /** What GetWatchVideo shows: the resume point (null when none counts) and the played time. */
    public record Resume(Integer positionSec, int playedSec) {
    }

    /** One History entry, with its video's card fields. */
    public record Entry(UUID videoId, Instant lastWatchedAt, boolean finished, Integer resumePositionSec, String title,
            String thumbnailKey, UUID vendorId, String channelName, int durationSec, long viewCount,
            Instant publishedAt) {
    }

    /** Where a page starts: after this entry (null = from the top). */
    public record After(Instant lastWatchedAt, UUID videoId) {
    }

    private static final String SAVE = """
            INSERT INTO watch_history AS h (user_id, video_id, position_s, played_s, finished, last_watched_at)
            VALUES (:user, :video, :position, CASE WHEN :ended THEN 0
                    ELSE LEAST(:sent, CASE WHEN CAST(:start AS timestamptz) IS NULL THEN 0
                        ELSE GREATEST(0, floor(extract(epoch FROM now() - CAST(:start AS timestamptz)))) END)::int END,
                :ended, now())
            ON CONFLICT (user_id, video_id) DO UPDATE SET
                position_s = EXCLUDED.position_s,
                played_s = CASE WHEN EXCLUDED.finished THEN 0 ELSE GREATEST(
                    CASE WHEN h.last_watched_at < now() - make_interval(days => :days) THEN 0 ELSE h.played_s END,
                    LEAST(:sent::bigint,
                        CASE WHEN h.last_watched_at < now() - make_interval(days => :days) THEN 0 ELSE h.played_s END
                        + CASE WHEN CAST(:start AS timestamptz) IS NULL THEN 0
                            ELSE GREATEST(0, floor(extract(epoch FROM now()
                                - GREATEST(CAST(:start AS timestamptz), h.last_watched_at)))) END))::int END,
                finished = EXCLUDED.finished,
                last_watched_at = now(),
                version = h.version + 1
            """;

    private final JdbcTemplate sql;
    private final NamedParameterJdbcTemplate named;

    public HistoryStore(JdbcTemplate sql) {
        this.sql = sql;
        this.named = new NamedParameterJdbcTemplate(sql);
    }

    /** One save: the row is made by the first one and moved to the top by every one (last write wins, FR-RS-02). */
    public void save(Save save, int retentionDays) {
        named.update(SAVE, new MapSqlParameterSource()
                .addValue("user", save.userId())
                .addValue("video", save.videoId())
                .addValue("position", save.ended() ? null : save.positionSec(), java.sql.Types.INTEGER)
                .addValue("sent", save.playedSec())
                .addValue("ended", save.ended())
                .addValue("start", utc(save.streamStart()), java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("days", retentionDays));
    }

    /** The resume point and played time of a video for a user, as they count now (FR-RS-04, FR-RS-05, CR-20). */
    public Resume resume(UUID userId, UUID videoId, int retentionDays) {
        return sql.query("SELECT CASE WHEN NOT finished AND last_watched_at > now() - make_interval(days => ?)"
                + " THEN position_s END, CASE WHEN last_watched_at > now() - make_interval(days => ?) THEN played_s"
                + " ELSE 0 END FROM watch_history WHERE user_id = ? AND video_id = ?",
                (rs, n) -> new Resume((Integer) rs.getObject(1), rs.getInt(2)), retentionDays, retentionDays, userId,
                videoId).stream().findFirst().orElse(new Resume(null, 0));
    }

    /**
     * Up to {@code size} entries after {@code after}, newest first, only of AVAILABLE videos (FR-HI-07): with a search
     * on the title or the channel's name (FR-HI-04), or only the videos to continue (FR-HI-03).
     */
    public List<Entry> page(UUID userId, String search, boolean continueWatching, After after, int size,
            int retentionDays) {
        MapSqlParameterSource args = new MapSqlParameterSource().addValue("user", userId)
                .addValue("days", retentionDays).addValue("size", size);
        StringBuilder query = new StringBuilder("""
                SELECT h.video_id, h.last_watched_at, h.finished,
                    CASE WHEN NOT h.finished AND h.last_watched_at > now() - make_interval(days => :days)
                        THEN h.position_s END AS resume,
                    v.title, v.thumbnail_key, v.vendor_id, c.channel_name, v.duration_s, v.view_count, v.published_at
                FROM watch_history h
                JOIN videos v ON v.id = h.video_id AND v.status = 'AVAILABLE'
                LEFT JOIN vendor_copy c ON c.vendor_id = v.vendor_id
                WHERE h.user_id = :user
                """);
        if (search != null) {
            query.append(" AND (lower(v.title) LIKE '%' || lower(:search) || '%' ESCAPE '\\'"
                    + " OR lower(c.channel_name) LIKE '%' || lower(:search) || '%' ESCAPE '\\')");
            args.addValue("search", like(search));
        }
        if (continueWatching) {
            query.append(" AND h.position_s IS NOT NULL AND NOT h.finished"
                    + " AND h.last_watched_at > now() - make_interval(days => :days)");
        }
        if (after != null) {
            query.append(" AND (h.last_watched_at, h.video_id) < (:afterAt, :afterId)");
            args.addValue("afterAt", utc(after.lastWatchedAt()), java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                    .addValue("afterId", after.videoId());
        }
        query.append(" ORDER BY h.last_watched_at DESC, h.video_id DESC LIMIT :size");
        return named.query(query.toString(), args, HistoryStore::entry);
    }

    /** Removes one entry and its resume point; views and likes stay (FR-HI-05). */
    public int remove(UUID userId, UUID videoId) {
        return sql.update("DELETE FROM watch_history WHERE user_id = ? AND video_id = ?", userId, videoId);
    }

    /** Removes all of the user's entries, 1,000 at a time. */
    public int clear(UUID userId) {
        int removed = 0;
        int batch;
        do {
            batch = sql.update("DELETE FROM watch_history WHERE ctid IN (SELECT ctid FROM watch_history"
                    + " WHERE user_id = ? LIMIT " + CLEAR_BATCH + ")", userId);
            removed += batch;
        } while (batch == CLEAR_BATCH);
        return removed;
    }

    /** The text as a LIKE pattern's middle: %, _ and \ match only themselves. */
    static String like(String text) {
        return text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static Entry entry(ResultSet rs, int n) throws SQLException {
        return new Entry(rs.getObject("video_id", UUID.class), instant(rs.getTimestamp("last_watched_at")),
                rs.getBoolean("finished"), (Integer) rs.getObject("resume"), rs.getString("title"),
                rs.getString("thumbnail_key"), rs.getObject("vendor_id", UUID.class),
                Optional.ofNullable(rs.getString("channel_name")).orElse(""), rs.getInt("duration_s"),
                rs.getLong("view_count"), instant(rs.getTimestamp("published_at")));
    }

    private static java.time.OffsetDateTime utc(Instant time) {
        return time == null ? null : time.atOffset(java.time.ZoneOffset.UTC);
    }

    private static Instant instant(Timestamp time) {
        return time == null ? null : time.toInstant();
    }
}
