package com.sparta.video.upload;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.sparta.video.upload.UploadRules.CheckedUpload;

/**
 * The SQL of starting an upload (VID-02): vendor_copy (read), videos and uploads (§8.8). The inserts use ON CONFLICT
 * DO NOTHING, so a clash with a request running at the same moment leaves the transaction usable: the service then
 * reads which row it met and replies with its code (the partial unique keys and uploads_vendor_uk decide, §5.1).
 */
@Repository
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class UploadStore {

    /** The statuses whose title and description still count (CR-09, CR-11): the partial unique keys' WHERE (V2). */
    static final String COUNTED = "('UPLOADING', 'PREPARING', 'AVAILABLE', 'DELETE_FAILED')";

    /** The vendor as Video's copy has them; a NULL status (not copied yet) is not ACTIVE. */
    public record Vendor(String status, boolean rightsAccepted) {
    }

    /** A video of the channel that already has this title (titleClash) or else this description. */
    public record Clash(UUID videoId, String title, boolean titleClash) {
    }

    /** The new rows' values. */
    public record NewUpload(UUID videoId, UUID uploadId, UUID vendorId, String s3UploadId, String credentialHash,
            CheckedUpload checked) {
    }

    /**
     * A running upload with its video's declared size (VID-03). pauseKind MANUAL or null; endReason VENDOR_SUSPENDED,
     * VENDOR_REMOVED (VID-06) or null.
     */
    public record UploadRow(UUID uploadId, UUID videoId, UUID vendorId, String s3UploadId, String credentialHash,
            Instant lastActivityAt, String pauseKind, Instant pausedAt, long fileSize, String thumbnailExt,
            String endReason) {

        public boolean pausedManually() {
            return "MANUAL".equals(pauseKind);
        }
    }

    /** Why the sweeper ends an upload (VID-06). */
    public enum SweepRule { MANUAL_PAUSE, NETWORK, VENDOR_SUSPENDED, VENDOR_REMOVED }

    /** An upload the sweeper ends, and why. */
    public record Sweepable(UploadRow upload, SweepRule rule) {
    }

    /** A video that left UPLOADING: its new version (for the event) and its title. */
    public record EndedVideo(long version, String title) {
    }

    private static final String ROW = "SELECT u.id, u.video_id, u.vendor_id, u.s3_upload_id, u.credential_hash,"
            + " u.last_activity_at, u.pause_kind, u.paused_at, v.file_size, u.thumbnail_ext, u.end_reason";

    private static UploadRow row(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new UploadRow(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                rs.getString(4), rs.getString(5).strip(), rs.getTimestamp(6).toInstant(), rs.getString(7),
                rs.getTimestamp(8) == null ? null : rs.getTimestamp(8).toInstant(), rs.getLong(9), rs.getString(10),
                rs.getString(11));
    }

    private final JdbcTemplate sql;

    public UploadStore(JdbcTemplate sql) {
        this.sql = sql;
    }

    public Optional<Vendor> vendor(UUID vendorId) {
        List<Vendor> rows = sql.query("SELECT status, rights_accepted FROM vendor_copy WHERE vendor_id = ?",
                (rs, n) -> new Vendor(rs.getString(1), rs.getBoolean(2)), vendorId);
        return rows.stream().findFirst();
    }

    /** Lines up one vendor's starts until the transaction ends, so the checks below see each other's rows. */
    public void lockVendor(UUID vendorId) {
        sql.queryForObject("SELECT 1 FROM pg_advisory_xact_lock(hashtext('upload:' || ?))", Integer.class,
                vendorId.toString());
    }

    /** The vendor's running upload (FR-UP-21). */
    public Optional<UUID> activeUpload(UUID vendorId) {
        return sql.queryForList("SELECT id FROM uploads WHERE vendor_id = ?", UUID.class, vendorId).stream()
                .findFirst();
    }

    /** The running upload of this id, joined with its video. */
    public Optional<UploadRow> upload(UUID uploadId) {
        return sql.query(ROW + " FROM uploads u JOIN videos v ON v.id = u.video_id WHERE u.id = ?",
                (rs, n) -> row(rs), uploadId).stream().findFirst();
    }

    /**
     * The uploads the sweeper ends (VID-06), oldest activity first, at most {@code limit}: a vendor suspended or removed
     * (end_reason), a manual pause older than {@code manualPause} (FR-UP-11), or no heartbeat for {@code silence} and
     * not paused by hand (FR-UP-12). The database's clock decides, as it wrote the times.
     */
    public List<Sweepable> sweepable(java.time.Duration manualPause, java.time.Duration silence, int limit) {
        return sql.query(ROW + " FROM uploads u JOIN videos v ON v.id = u.video_id"
                + " WHERE u.end_reason IS NOT NULL"
                + " OR (u.pause_kind = 'MANUAL' AND u.paused_at < now() - make_interval(secs => ?))"
                + " OR (u.pause_kind IS NULL AND u.last_activity_at < now() - make_interval(secs => ?))"
                + " ORDER BY u.last_activity_at LIMIT ?", (rs, n) -> {
                    UploadRow upload = row(rs);
                    SweepRule rule = upload.endReason() != null ? SweepRule.valueOf(upload.endReason())
                            : upload.pausedManually() ? SweepRule.MANUAL_PAUSE : SweepRule.NETWORK;
                    return new Sweepable(upload, rule);
                }, manualPause.toSeconds(), silence.toSeconds(), limit);
    }

    /**
     * The sweeper's transaction, step 1 (VID-06): the row goes only while its rule still holds, so a resume, a heartbeat,
     * a complete or a cancel that came first wins (false). The row stays locked to the end of the transaction.
     */
    public boolean deleteIfSweepable(UUID uploadId, java.time.Duration manualPause, java.time.Duration silence) {
        return sql.update("DELETE FROM uploads WHERE id = ? AND (end_reason IS NOT NULL"
                + " OR (pause_kind = 'MANUAL' AND paused_at < now() - make_interval(secs => ?))"
                + " OR (pause_kind IS NULL AND last_activity_at < now() - make_interval(secs => ?)))", uploadId,
                manualPause.toSeconds(), silence.toSeconds()) == 1;
    }

    /**
     * The vendor was suspended or removed (VID-06, FR-VM-08): their upload gets this end reason (the first one stays).
     * The credential hashes of the uploads it marked, to delete them at once.
     */
    public List<String> markEndReason(UUID vendorId, String reason) {
        return sql.queryForList("UPDATE uploads SET end_reason = ?, version = version + 1 WHERE vendor_id = ?"
                + " AND end_reason IS NULL RETURNING credential_hash", String.class, reason, vendorId).stream()
                .map(String::strip).toList();
    }

    /**
     * The heartbeat of a part-URL request (FR-UP-12): last_activity_at = now. False when the upload ended meanwhile
     * (the row is gone).
     */
    public boolean touchActivity(UUID uploadId) {
        return sql.update("UPDATE uploads SET last_activity_at = now(), version = version + 1 WHERE id = ?",
                uploadId) == 1;
    }

    /** A manual pause (VID-05, FR-UP-09): only when not paused yet, so a repeat keeps the first paused_at. */
    public boolean pause(UUID uploadId) {
        return sql.update("UPDATE uploads SET pause_kind = 'MANUAL', paused_at = now(), version = version + 1"
                + " WHERE id = ? AND pause_kind IS NULL", uploadId) == 1;
    }

    /**
     * Resume (VID-05, FR-UP-09, FR-UP-10): no pause any more, and the activity is now (the 10-minute rule starts again).
     * False when the upload ended meanwhile (the row is gone).
     */
    public boolean resume(UUID uploadId) {
        return sql.update("UPDATE uploads SET pause_kind = NULL, paused_at = NULL, last_activity_at = now(),"
                + " version = version + 1 WHERE id = ?", uploadId) == 1;
    }

    /**
     * The end's transaction, step 1 (cancel VID-05 and the sweeper VID-06, decisions D137 a and D142 a): UPLOADING →
     * UPLOAD_ENDED, only from UPLOADING, so whoever moved the video first wins (empty).
     */
    public Optional<EndedVideo> endUpload(UUID videoId) {
        return sql.query("UPDATE videos SET status = 'UPLOAD_ENDED', version = version + 1 WHERE id = ?"
                + " AND status = 'UPLOADING' RETURNING version, title",
                (rs, n) -> new EndedVideo(rs.getLong(1), rs.getString(2)), videoId).stream().findFirst();
    }

    /** A video moved to PREPARING: its new version (for the events) and its title. */
    public record Prepared(long version, String title) {
    }

    /**
     * Complete's transaction, step 1 (VID-04): UPLOADING → PREPARING, only from UPLOADING, so a sweeper or a cancel that
     * ended the upload first wins (nothing changes, empty).
     */
    public Optional<Prepared> markPreparing(UUID videoId) {
        return sql.query("UPDATE videos SET status = 'PREPARING', version = version + 1 WHERE id = ?"
                + " AND status = 'UPLOADING' RETURNING version, title",
                (rs, n) -> new Prepared(rs.getLong(1), rs.getString(2)), videoId).stream().findFirst();
    }

    /** The upload's row goes (it exists only while uploading); false when it was already gone. */
    public boolean deleteUpload(UUID uploadId) {
        return sql.update("DELETE FROM uploads WHERE id = ?", uploadId) == 1;
    }

    /** A processing attempt, QUEUED (attempt 1 at complete; VID-07 adds the retries). */
    public void insertJob(UUID jobId, UUID videoId, int attempt) {
        sql.update("INSERT INTO processing_jobs (id, video_id, attempt, status) VALUES (?, ?, ?, 'QUEUED')", jobId,
                videoId, attempt);
    }

    /** The video's declared file size, or nothing when there is no such video. */
    public Optional<Long> fileSize(UUID videoId) {
        return sql.queryForList("SELECT file_size FROM videos WHERE id = ?", Long.class, videoId).stream().findFirst();
    }

    /** The video's status, or nothing when there is no such video. */
    public Optional<String> videoStatus(UUID videoId) {
        return sql.queryForList("SELECT status FROM videos WHERE id = ?", String.class, videoId).stream().findFirst();
    }

    /**
     * A counted video of the channel with this title key or description key; a title clash first. The description is
     * compared on its md5, as videos_description_uk indexes it (V2), so the query uses that index.
     */
    public Optional<Clash> clash(UUID vendorId, String titleKey, String descriptionKey) {
        return sql.query("SELECT id, title, title_key = ? FROM videos WHERE vendor_id = ? AND status IN " + COUNTED
                + " AND (title_key = ? OR md5(description_key) = md5(?)) ORDER BY title_key = ? DESC LIMIT 1",
                (rs, n) -> new Clash(rs.getObject(1, UUID.class), rs.getString(2), rs.getBoolean(3)),
                titleKey, vendorId, titleKey, descriptionKey, titleKey).stream().findFirst();
    }

    /** The video, UPLOADING; false when a unique key clashed (nothing written). */
    public boolean insertVideo(NewUpload upload) {
        CheckedUpload c = upload.checked();
        return sql.update("INSERT INTO videos (id, vendor_id, status, title, description, title_key, description_key,"
                + " file_size, width, height, duration_s) VALUES (?, ?, 'UPLOADING', ?, ?, ?, ?, ?, ?, ?, ?)"
                + " ON CONFLICT DO NOTHING", upload.videoId(), upload.vendorId(), c.title(), c.description(),
                c.titleKey(), c.descriptionKey(), c.sizeBytes(), c.width(), c.height(), c.durationSec()) == 1;
    }

    /** The upload, its activity now; false when the vendor already has one (nothing written). */
    public boolean insertUpload(NewUpload upload) {
        return sql.update("INSERT INTO uploads (id, video_id, vendor_id, s3_upload_id, credential_hash,"
                + " thumbnail_ext, last_activity_at) VALUES (?, ?, ?, ?, ?, ?, now()) ON CONFLICT DO NOTHING",
                upload.uploadId(), upload.videoId(), upload.vendorId(), upload.s3UploadId(), upload.credentialHash(),
                upload.checked().thumbnailExtension()) == 1;
    }
}
