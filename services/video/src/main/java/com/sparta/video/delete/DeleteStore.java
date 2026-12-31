package com.sparta.video.delete;

import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The SQL of a delete request (VID-16, §5.7 Flow 7): the video hidden by one conditional update, so of two requests
 * at once only one passes (BR-DL-02), and its delete_jobs row.
 */
@Repository
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class DeleteStore {

    /** The hidden video as the event needs it. */
    public record Hidden(UUID videoId, UUID vendorId, String title, long version) {
    }

    private final JdbcTemplate sql;

    public DeleteStore(JdbcTemplate sql) {
        this.sql = sql;
    }

    /** AVAILABLE, PREPARING or REJECTED → DELETING with the reason; empty when the video was in no such state. */
    public Optional<Hidden> hide(UUID videoId, UUID vendorId, String reason, boolean reported) {
        return sql.query("UPDATE videos SET status = 'DELETING', deleted_at = now(), delete_reason = ?,"
                + " delete_reported = ?, version = version + 1 WHERE id = ? AND vendor_id = ?"
                + " AND status IN ('AVAILABLE', 'PREPARING', 'REJECTED') RETURNING id, vendor_id, title, version",
                (rs, n) -> new Hidden(rs.getObject("id", UUID.class), rs.getObject("vendor_id", UUID.class),
                        rs.getString("title"), rs.getLong("version")),
                reason, reported, videoId, vendorId).stream().findFirst();
    }

    /** The status of the vendor's own video; empty for another vendor's or an unknown one. */
    public Optional<String> ownStatus(UUID videoId, UUID vendorId) {
        return sql.queryForList("SELECT status FROM videos WHERE id = ? AND vendor_id = ?", String.class, videoId,
                vendorId).stream().findFirst();
    }

    /** The clean-up to do, due now. */
    public void addJob(UUID videoId) {
        sql.update("INSERT INTO delete_jobs (video_id, attempts, next_try_at) VALUES (?, 0, now())", videoId);
    }
}
