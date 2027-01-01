package com.sparta.video.delete;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The SQL of a delete (VID-16, §5.7 Flow 7, §8.8): the request hides the video by one conditional update, so of two
 * requests at once only one passes (BR-DL-02), and adds its delete_jobs row; the job video.delete-jobs claims the due
 * rows one by one (FOR UPDATE SKIP LOCKED, so a paused pod coming back skips a row another run holds), then ends each
 * as DELETED or tries it again later.
 */
@Repository
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class DeleteStore {

    /** One reported delete as the Super Admin's page shows it (VID-23); the channel name "" when not copied. */
    public record Reported(String vendorName, String title, String reason, Instant deletedAt) {
    }

    /** A page of reported deletes with the total, read at one moment. */
    public record ReportedPage(List<Reported> items, int total) {
    }

    /** Reported deletes, newest first (videos_reported_idx); a removed vendor's name from its DELETED copy row. */
    private static final String REPORTED = "SELECT coalesce(c.channel_name, '') AS vendor_name, v.title,"
            + " v.delete_reason, v.deleted_at FROM videos v LEFT JOIN vendor_copy c ON c.vendor_id = v.vendor_id"
            + " WHERE v.delete_reported ORDER BY v.deleted_at DESC, v.id DESC LIMIT ? OFFSET ?";
    private static final String REPORTED_COUNT = "SELECT count(*) FROM videos WHERE delete_reported";

    /** A due clean-up: its video and the tries it has had. */
    public record Job(UUID videoId, int attempts) {
    }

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

    /**
     * A removed vendor's videos (VID-18, FR-VM-07, D178 a): every AVAILABLE, PREPARING, REJECTED or DELETE_FAILED one
     * DELETING with the reason {@code reason}, not reported, in one statement that locks them; the ones it changed.
     */
    public List<Hidden> hideAllOf(UUID vendorId, String reason) {
        return sql.query("UPDATE videos SET status = 'DELETING', deleted_at = now(), delete_reason = ?,"
                + " delete_reported = false, version = version + 1 WHERE vendor_id = ?"
                + " AND status IN ('AVAILABLE', 'PREPARING', 'REJECTED', 'DELETE_FAILED')"
                + " RETURNING id, vendor_id, title, version",
                (rs, n) -> new Hidden(rs.getObject("id", UUID.class), rs.getObject("vendor_id", UUID.class),
                        rs.getString("title"), rs.getLong("version")),
                reason, vendorId);
    }

    /** A fresh clean-up of each video, due now, in one statement; a row still there starts again (as delete again). */
    public void addJobs(List<UUID> videoIds) {
        if (videoIds.isEmpty()) {
            return;
        }
        sql.update("INSERT INTO delete_jobs (video_id, attempts, next_try_at) SELECT id, 0, now()"
                + " FROM unnest(?::uuid[]) AS ids (id) ON CONFLICT (video_id)"
                + " DO UPDATE SET attempts = 0, next_try_at = now(), last_error = NULL",
                videoIds.stream().map(UUID::toString).collect(java.util.stream.Collectors.joining(",", "{", "}")));
    }

    /** The status of the vendor's own video; empty for another vendor's or an unknown one. */
    public Optional<String> ownStatus(UUID videoId, UUID vendorId) {
        return sql.queryForList("SELECT status FROM videos WHERE id = ? AND vendor_id = ?", String.class, videoId,
                vendorId).stream().findFirst();
    }

    /**
     * Delete again (VID-17): DELETE_FAILED → DELETING; false when the video was in no such state. The reason and the
     * time of the first delete stay.
     */
    public boolean hideAgain(UUID videoId, UUID vendorId) {
        return sql.update("UPDATE videos SET status = 'DELETING', version = version + 1 WHERE id = ? AND vendor_id = ?"
                + " AND status = 'DELETE_FAILED'", videoId, vendorId) == 1;
    }

    /** A fresh clean-up, due now; a row still there starts again from 0 tries, its old error gone (D176 a). */
    public void addJobAgain(UUID videoId) {
        sql.update("INSERT INTO delete_jobs (video_id, attempts, next_try_at) VALUES (?, 0, now())"
                + " ON CONFLICT (video_id) DO UPDATE SET attempts = 0, next_try_at = now(), last_error = NULL", videoId);
    }

    /**
     * The Super Admin's page of reasons vendors chose to report (VID-23, FR-VM-09, D195 a): every video with
     * delete_reported, whatever its status (DELETING, DELETE_FAILED, DELETED), and the total, in one read-only
     * REPEATABLE READ transaction so the total matches the page. Unreported reasons are never read here.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ReportedPage reported(int size, long offset) {
        List<Reported> items = sql.query(REPORTED, (rs, n) -> new Reported(rs.getString("vendor_name"),
                rs.getString("title"), rs.getString("delete_reason"), rs.getTimestamp("deleted_at").toInstant()),
                size, offset);
        Integer total = sql.queryForObject(REPORTED_COUNT, Integer.class);
        return new ReportedPage(items, total == null ? 0 : total);
    }

    /** The clean-up to do, due now. */
    public void addJob(UUID videoId) {
        sql.update("INSERT INTO delete_jobs (video_id, attempts, next_try_at) VALUES (?, 0, now())", videoId);
    }

    /** The oldest due row, locked until the transaction ends; empty when none is due or the others are held. */
    public Optional<Job> claimDue() {
        return sql.query("SELECT video_id, attempts FROM delete_jobs WHERE next_try_at <= now()"
                + " ORDER BY next_try_at LIMIT 1 FOR UPDATE SKIP LOCKED",
                (rs, n) -> new Job(rs.getObject("video_id", UUID.class), rs.getInt("attempts"))).stream().findFirst();
    }

    /**
     * The files are gone: the video's history and view rows deleted (FR-HI-07, NFR-DI-08), the video the tombstone
     * DELETED (FR-DL-14) and the row removed.
     */
    public void finish(UUID videoId) {
        sql.update("DELETE FROM watch_history WHERE video_id = ?", videoId);
        sql.update("DELETE FROM views WHERE video_id = ?", videoId);
        sql.update("UPDATE videos SET status = 'DELETED', version = version + 1 WHERE id = ? AND status = 'DELETING'",
                videoId);
        sql.update("DELETE FROM delete_jobs WHERE video_id = ?", videoId);
    }

    /** A failed try: counted, the next one after {@code waitSec}, and what failed (an error code, never a reason). */
    public void retry(UUID videoId, int attempts, int waitSec, String error) {
        sql.update("UPDATE delete_jobs SET attempts = ?, next_try_at = now() + make_interval(secs => ?), last_error = ?"
                + " WHERE video_id = ?", attempts, waitSec, error, videoId);
    }

    /** The last try failed: DELETE_FAILED, still hidden; delete-again (VID-17) adds a new row. */
    public void fail(UUID videoId) {
        sql.update("UPDATE videos SET status = 'DELETE_FAILED', version = version + 1 WHERE id = ?"
                + " AND status = 'DELETING'", videoId);
        sql.update("DELETE FROM delete_jobs WHERE video_id = ?", videoId);
    }

    /** The rows still to do, for video_delete_jobs_pending. */
    public long pending() {
        Long n = sql.queryForObject("SELECT count(*) FROM delete_jobs", Long.class);
        return n == null ? 0 : n;
    }
}
