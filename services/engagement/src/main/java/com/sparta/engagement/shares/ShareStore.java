package com.sparta.engagement.shares;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** The SQL of shares (ENG-12): the copy row and the friend pairs read FOR SHARE, the rows of a click. */
@Repository
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class ShareStore {

    /** The video's title, if it is AVAILABLE; a row lock that a delete (marking it DELETED) waits for. */
    public record Video(String status, String title) {
    }

    /** A new row: its id and the friend it is for. */
    public record Row(UUID id, UUID to) {
    }

    private static final String VIDEO = "SELECT status, title FROM video_copy WHERE video_id = ? FOR SHARE";
    /** My FRIENDS pairs with the ids given, locked in id order (D243 a): a removal waits, or is seen. */
    private static final String FRIENDS = "SELECT CASE WHEN user_lo = ? THEN user_hi ELSE user_lo END AS friend"
            + " FROM friend_pairs WHERE status = 'FRIENDS'"
            + " AND ((user_lo = ? AND user_hi = ANY (?::uuid[])) OR (user_hi = ? AND user_lo = ANY (?::uuid[])))"
            + " ORDER BY id FOR SHARE";
    private static final String INSERT = "INSERT INTO shares (id, from_user, to_user, video_id, client_request_id)"
            + " SELECT t.id, ?, t.to_user, ?, ? FROM unnest(?::uuid[], ?::uuid[]) AS t(id, to_user)"
            + " ON CONFLICT (from_user, client_request_id, to_user) DO NOTHING RETURNING id, to_user";
    /** On shares_request_uk. */
    private static final String COUNT = "SELECT count(*) FROM shares WHERE from_user = ? AND client_request_id = ?";

    private final JdbcTemplate sql;

    public ShareStore(JdbcTemplate sql) {
        this.sql = sql;
    }

    /** The copy row, shared-locked for the rest of the transaction; empty when the video is not there. */
    public Optional<Video> lockVideo(UUID videoId) {
        return sql.query(VIDEO, (rs, n) -> new Video(rs.getString("status"), rs.getString("title")), videoId).stream()
                .findFirst();
    }

    /** Which of {@code ids} are my friends right now, their pairs shared-locked for the rest of the transaction. */
    public Set<UUID> lockFriends(UUID me, List<UUID> ids) {
        UUID[] array = ids.toArray(UUID[]::new);
        return new HashSet<>(sql.queryForList(FRIENDS, UUID.class, me, me, array, me, array));
    }

    /** One row per friend; only the new ones come back (a repeat of the click: none). */
    public List<Row> insert(UUID me, UUID videoId, UUID key, List<UUID> rowIds, List<UUID> friends) {
        return sql.query(INSERT, (rs, n) -> new Row(rs.getObject("id", UUID.class), rs.getObject("to_user", UUID.class)),
                me, videoId, key, rowIds.toArray(UUID[]::new), friends.toArray(UUID[]::new));
    }

    /** The rows of my click. */
    public long count(UUID me, UUID key) {
        Long count = sql.queryForObject(COUNT, Long.class, me, key);
        return count == null ? 0 : count;
    }
}
