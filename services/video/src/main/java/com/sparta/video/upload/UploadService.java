package com.sparta.video.upload;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.id.Ids;
import com.sparta.video.upload.RawStorage.PresignedPut;
import com.sparta.video.upload.UploadCredentials.Issued;
import com.sparta.video.upload.UploadRules.CheckedUpload;
import com.sparta.video.upload.UploadStore.Clash;
import com.sparta.video.upload.UploadStore.NewUpload;
import com.sparta.video.upload.UploadStore.Vendor;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Start an upload (VID-02, §5.1 Flow 1, FR-UP-01 to FR-UP-07, FR-UP-21, FR-PR-09, FR-VM-11, A-12). It runs in the
 * transaction of the Idempotency-Key ({@code @Idempotent} on the controller), so a repeat of the key gets the same 201,
 * with the same credential, and does nothing again (AC-8):
 *
 * <ol>
 *   <li>vendor_copy: missing or not ACTIVE → FORBIDDEN; rights not accepted → CONTENT_RIGHTS_NOT_ACCEPTED.</li>
 *   <li>The form and file rules ({@link UploadRules}).</li>
 *   <li>The vendor's lock, then: an upload running → UPLOAD_IN_PROGRESS (a video still PREPARING has no uploads row,
 *       so it doesn't block); a counted video with the same title or description key → DUPLICATE_TITLE /
 *       DUPLICATE_DESCRIPTION with details.videoId and details.title. The upload check comes first: a second start
 *       of the same form (two tabs) is UPLOAD_IN_PROGRESS, not a duplicate of its own video.</li>
 *   <li>S3 CreateMultipartUpload, then the credential in Redis (its hash goes in the row), then the rows (UUIDv7
 *       ids). A clash at the insert (the lock makes it rare: only another pod's start without it) is the same codes.</li>
 *   <li>The thumbnail's presigned PUT; the 201.</li>
 * </ol>
 *
 * Against orphans: when the transaction doesn't commit, for any reason after S3 (a code above, the database or Redis
 * down, the idempotency record), the S3 upload is aborted and the credential deleted. Metric
 * {@code video_upload_started_total{result=started|<error code>}}; log upload.started. The credential and the URLs are
 * never logged.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class UploadService {

    /** UploadStarted of video-api.yaml. toString never shows the credential or the URL. */
    public record UploadStarted(UUID uploadId, UUID videoId, String uploadCredential, long uploadCredentialIdleTtlSec,
            long minPartBytes, long maxPartBytes, int maxParts, ThumbnailUpload thumbnailUpload) {

        @Override
        public String toString() {
            return "UploadStarted[uploadId=" + uploadId + ", videoId=" + videoId + ", uploadCredential=<hidden>]";
        }
    }

    /** The thumbnail's presigned PUT. */
    public record ThumbnailUpload(String url, String method, Map<String, String> headers, long expiresInSec) {

        @Override
        public String toString() {
            return "ThumbnailUpload[url=<hidden>, method=" + method + "]";
        }
    }

    static final String ACTIVE = "ACTIVE";
    /** Prometheus shows it as video_upload_started_total. */
    static final String METRIC = "video.upload.started";

    private static final Logger log = LoggerFactory.getLogger(UploadService.class);

    private final UploadRules rules;
    private final UploadStore store;
    private final RawStorage storage;
    private final UploadCredentials credentials;
    private final UploadProperties settings;
    private final MeterRegistry meters;
    private final Clock clock;

    @Autowired
    public UploadService(UploadRules rules, UploadStore store, RawStorage storage, UploadCredentials credentials,
            UploadProperties settings, MeterRegistry meters) {
        this(rules, store, storage, credentials, settings, meters, Clock.systemUTC());
    }

    UploadService(UploadRules rules, UploadStore store, RawStorage storage, UploadCredentials credentials,
            UploadProperties settings, MeterRegistry meters, Clock clock) {
        this.rules = rules;
        this.store = store;
        this.storage = storage;
        this.credentials = credentials;
        this.settings = settings;
        this.meters = meters;
        this.clock = clock;
    }

    /** POST /v1/uploads for this vendor, inside the idempotency transaction. */
    public UploadStarted start(UUID vendorId, StartUploadRequest request) {
        try {
            UploadStarted started = started(vendorId, request);
            meters.counter(METRIC, "result", "started").increment();
            return started;
        } catch (SpartaException e) {
            meters.counter(METRIC, "result", e.code().name().toLowerCase(Locale.ROOT)).increment();
            throw e;
        }
    }

    private UploadStarted started(UUID vendorId, StartUploadRequest request) {
        Vendor vendor = store.vendor(vendorId).orElseThrow(() -> new SpartaException(ErrorCode.FORBIDDEN));
        if (!ACTIVE.equals(vendor.status())) {
            throw new SpartaException(ErrorCode.FORBIDDEN);
        }
        if (!vendor.rightsAccepted()) {
            throw new SpartaException(ErrorCode.CONTENT_RIGHTS_NOT_ACCEPTED);
        }
        CheckedUpload checked = rules.check(request);
        store.lockVendor(vendorId);
        refuseClashes(vendorId, checked);

        UUID videoId = Ids.newId();
        UUID uploadId = Ids.newId();
        String s3UploadId = storage.start(videoId);
        Cleanup cleanup = new Cleanup(videoId, s3UploadId);
        TransactionSynchronizationManager.registerSynchronization(cleanup);
        Issued issued = credentials.issue(videoId, uploadId, vendorId, clock.instant());
        cleanup.credentialHash = issued.hash();

        NewUpload upload = new NewUpload(videoId, uploadId, vendorId, s3UploadId, issued.hash(), checked);
        if (!store.insertVideo(upload)) {
            refuseClashes(vendorId, checked);
            throw new SpartaException(ErrorCode.UPLOAD_IN_PROGRESS);   // the clash was its own id: not possible
        }
        if (!store.insertUpload(upload)) {
            throw new SpartaException(ErrorCode.UPLOAD_IN_PROGRESS);
        }
        PresignedPut thumbnail = storage.thumbnailPut(videoId, checked.thumbnailType(), checked.thumbnailExtension(),
                request.thumbnail().sizeBytes());

        log.atInfo().addKeyValue("event", "upload.started").addKeyValue("videoId", videoId)
                .addKeyValue("uploadId", uploadId).addKeyValue("vendorId", vendorId)
                .addKeyValue("sizeBytes", checked.sizeBytes()).addKeyValue("height", checked.height())
                .log("upload.started");
        return new UploadStarted(uploadId, videoId, issued.credential(), settings.credentialIdle().toSeconds(),
                settings.partMinBytes(), settings.partMaxBytes(), UploadProperties.MAX_PARTS,
                new ThumbnailUpload(thumbnail.url(), "PUT", thumbnail.headers(), thumbnail.expiresInSec()));
    }

    /** UPLOAD_IN_PROGRESS, then DUPLICATE_TITLE, then DUPLICATE_DESCRIPTION; nothing when there is none. */
    private void refuseClashes(UUID vendorId, CheckedUpload checked) {
        if (store.activeUpload(vendorId).isPresent()) {
            throw new SpartaException(ErrorCode.UPLOAD_IN_PROGRESS);
        }
        Clash clash = store.clash(vendorId, checked.titleKey(), checked.descriptionKey()).orElse(null);
        if (clash != null) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("videoId", clash.videoId().toString());
            details.put("title", clash.title());
            throw new SpartaException(clash.titleClash() ? ErrorCode.DUPLICATE_TITLE
                    : ErrorCode.DUPLICATE_DESCRIPTION, clash.titleClash() ? "title" : "description", details);
        }
    }

    /** Undoes S3 and the credential when the transaction doesn't commit. */
    private final class Cleanup implements TransactionSynchronization {

        private final UUID videoId;
        private final String s3UploadId;
        private String credentialHash;

        Cleanup(UUID videoId, String s3UploadId) {
            this.videoId = videoId;
            this.s3UploadId = s3UploadId;
        }

        @Override
        public void afterCompletion(int status) {
            if (status == STATUS_COMMITTED) {
                return;
            }
            storage.abort(videoId, s3UploadId);   // a failure is logged there; the lifecycle rule is the safety net
            if (credentialHash != null) {
                try {
                    credentials.delete(credentialHash);
                } catch (RuntimeException e) {
                    log.atWarn().addKeyValue("event", "upload.credential_not_deleted").addKeyValue("videoId", videoId)
                            .log("upload.credential_not_deleted: it ends with its idle life");
                }
            }
        }
    }
}
