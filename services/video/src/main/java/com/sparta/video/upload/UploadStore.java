package com.sparta.video.upload;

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
                + " last_activity_at) VALUES (?, ?, ?, ?, ?, now()) ON CONFLICT DO NOTHING", upload.uploadId(),
                upload.videoId(), upload.vendorId(), upload.s3UploadId(), upload.credentialHash()) == 1;
    }
}
