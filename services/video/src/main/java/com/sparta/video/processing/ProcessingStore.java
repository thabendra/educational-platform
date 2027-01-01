package com.sparta.video.processing;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * The SQL of a processing result (VID-07, §5.2): videos (status and the processing fields), processing_jobs and
 * vendor_copy (read). Every change of status is conditional on the status it leaves, so a repeated or late result
 * changes nothing (0 rows, empty): nothing is published or rejected twice.
 */
@Repository
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class ProcessingStore {

    /** A video that changed status: what its event needs. */
    public record Changed(UUID vendorId, String title, String description, long version, Instant publishedAt) {
    }

    /** The channel's name as Video's copy has it, with Account's version of it. */
    public record Channel(String name, long nameVersion) {
    }

    /** What a DONE result brings (the Worker's probe after rotation, the ladder it made, the card image). */
    public record Processed(List<String> ladder, int durationSec, int width, int height, String thumbnailKey) {
    }

    /** One video as VideoLookupService/GetVideoSummary answers it (VID-20). */
    public record Summary(UUID id, UUID vendorId, String status, String title, String thumbnailKey, long version) {
    }

    /** GetVideoSummary's limit on the database (VID-20 resilience, D185 a): well inside Chat's 1 s deadline. */
    static final String SUMMARY_TIMEOUT = "500ms";

    /** The raw purge's walk (VID-22): the first batch, then each after the last one seen. */
    private static final String RAW_DUE = "SELECT id, published_at FROM videos WHERE status = 'AVAILABLE'"
            + " AND raw_deleted_at IS NULL AND published_at < now() - make_interval(secs => ?)";
    private static final String RAW_ORDER = " ORDER BY published_at, id LIMIT ?";
    private static final String RAW_DUE_FIRST = RAW_DUE + RAW_ORDER;
    private static final String RAW_DUE_AFTER = RAW_DUE + " AND (published_at, id) > (?, ?)" + RAW_ORDER;

    private static final String RETURNING = " RETURNING vendor_id, title, description, version, published_at";

    private final JdbcTemplate sql;

    public ProcessingStore(JdbcTemplate sql) {
        this.sql = sql;
    }

    /**
     * One video, read now (no cache: one deleted a moment ago is DELETING, never AVAILABLE); empty when unknown. At most
     * {@value #SUMMARY_TIMEOUT} in the database: slower is a QueryTimeoutException, answered UNAVAILABLE.
     */
    @Transactional(readOnly = true)
    public Optional<Summary> summary(UUID videoId) {
        sql.execute("SET LOCAL statement_timeout = '" + SUMMARY_TIMEOUT + "'");
        return sql.query("SELECT id, vendor_id, status, title, thumbnail_key, version FROM videos WHERE id = ?",
                (rs, n) -> new Summary(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getLong(6)), videoId).stream().findFirst();
    }

    /** A video whose raw upload may go (VID-22): the walk's position is its (publishedAt, id). */
    public record RawDue(UUID id, Instant publishedAt) {
    }

    /**
     * Up to {@code limit} AVAILABLE videos published more than {@code retention} ago whose raw upload is still kept,
     * oldest first, after {@code after} (null: from the start), on videos_raw_purge_idx (V9).
     */
    public List<RawDue> rawPurgeBatch(java.time.Duration retention, RawDue after, int limit) {
        org.springframework.jdbc.core.RowMapper<RawDue> row = (rs, n) -> new RawDue(rs.getObject(1, UUID.class),
                rs.getTimestamp(2).toInstant());
        if (after == null) {
            return sql.query(RAW_DUE_FIRST, row, retention.toSeconds(), limit);
        }
        return sql.query(RAW_DUE_AFTER, row, retention.toSeconds(),
                java.sql.Timestamp.from(after.publishedAt()), after.id(), limit);
    }

    /** The raw upload is gone (§8.11); false when the video was deleted or marked meanwhile. */
    public boolean rawDeleted(UUID videoId) {
        return sql.update("UPDATE videos SET raw_deleted_at = now(), version = version + 1 WHERE id = ?"
                + " AND status = 'AVAILABLE' AND raw_deleted_at IS NULL", videoId) == 1;
    }

    /** DONE: PREPARING → AVAILABLE with published_at now (VG-14) and the processing fields. */
    public Optional<Changed> publish(UUID videoId, Processed done) {
        return one("UPDATE videos SET status = 'AVAILABLE', published_at = now(), ladder = ?::varchar(8)[],"
                + " duration_s = ?, width = ?, height = ?, thumbnail_key = ?, version = version + 1"
                + " WHERE id = ? AND status = 'PREPARING'" + RETURNING, array(done.ladder()), done.durationSec(),
                done.width(), done.height(), done.thumbnailKey(), videoId);
    }

    /** REJECTED: PREPARING → REJECTED with the plain reason (FR-PR-04, CR-09); the raw file stays (§8.11). */
    public Optional<Changed> reject(UUID videoId, String reason) {
        return one("UPDATE videos SET status = 'REJECTED', rejected_reason = ?, version = version + 1"
                + " WHERE id = ? AND status = 'PREPARING'" + RETURNING, reason, videoId);
    }

    /** FAILED: PREPARING → DELETING with the plain reason (FR-PR-06); the files go next. */
    public Optional<Changed> startDeleting(UUID videoId, String reason) {
        return one("UPDATE videos SET status = 'DELETING', rejected_reason = ?, version = version + 1"
                + " WHERE id = ? AND status = 'PREPARING'" + RETURNING, reason, videoId);
    }

    /**
     * After the deletes of a FAILED video: DELETED (the tombstone; deleted_at and raw_deleted_at now) when the files
     * are gone, else DELETE_FAILED (the vendor sees "Delete again", VID-17). Only from DELETING.
     */
    public boolean finishDeleting(UUID videoId, boolean filesGone) {
        return sql.update(filesGone
                ? "UPDATE videos SET status = 'DELETED', deleted_at = now(), raw_deleted_at = now(),"
                        + " version = version + 1 WHERE id = ? AND status = 'DELETING'"
                : "UPDATE videos SET status = 'DELETE_FAILED', version = version + 1 WHERE id = ?"
                        + " AND status = 'DELETING'", videoId) == 1;
    }

    /** The job's end: DONE, or FAILED with the reason code; only while it was QUEUED or RUNNING. */
    public boolean finishJob(UUID jobId, boolean done, String error) {
        return sql.update("UPDATE processing_jobs SET status = ?, error = ?, finished_at = now(),"
                + " version = version + 1 WHERE id = ? AND status IN ('QUEUED', 'RUNNING')", done ? "DONE" : "FAILED",
                error, jobId) == 1;
    }

    public Optional<String> status(UUID videoId) {
        return sql.queryForList("SELECT status FROM videos WHERE id = ?", String.class, videoId).stream().findFirst();
    }

    /** The vendor's channel name and its version (video.published carries both, so copies keep the newest). */
    public Optional<Channel> channel(UUID vendorId) {
        return sql.query("SELECT channel_name, name_version FROM vendor_copy WHERE vendor_id = ?",
                (rs, n) -> new Channel(rs.getString(1), rs.getLong(2)), vendorId).stream().findFirst();
    }

    /** One video of a sync page; thumbKey and publishedAt are null for a video deleted before it was published. */
    public record SyncRow(UUID videoId, UUID vendorId, String status, String title, String thumbKey,
            String channelName, long channelNameVersion, Instant publishedAt, long version) {
    }

    /**
     * A page of ListVideosForSync (VID-07, PLT-06): AVAILABLE and DELETED videos after {@code afterId}, in id order,
     * with the channel's name and version from vendor_copy (empty and 0 when the copy has no row).
     */
    public List<SyncRow> syncPage(UUID afterId, int size) {
        return sql.query("SELECT v.id, v.vendor_id, v.status, v.title, v.thumbnail_key, c.channel_name, c.name_version,"
                + " v.published_at, v.version FROM videos v LEFT JOIN vendor_copy c ON c.vendor_id = v.vendor_id"
                + " WHERE v.status IN ('AVAILABLE', 'DELETED') AND v.id > ? ORDER BY v.id LIMIT ?",
                (rs, n) -> new SyncRow(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getString(6), rs.getLong(7),
                        rs.getTimestamp(8) == null ? null : rs.getTimestamp(8).toInstant(), rs.getLong(9)),
                afterId, size);
    }

    private Optional<Changed> one(String statement, Object... args) {
        return sql.query(statement, (rs, n) -> new Changed(rs.getObject(1, UUID.class), rs.getString(2),
                rs.getString(3), rs.getLong(4), rs.getTimestamp(5) == null ? null : rs.getTimestamp(5).toInstant()),
                args).stream().findFirst();
    }

    /** A PostgreSQL array literal of the ladder's labels: {1080p,720p}. */
    static String array(List<String> labels) {
        return "{" + String.join(",", labels) + "}";
    }
}
