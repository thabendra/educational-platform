package com.sparta.video.upload;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.sparta.contracts.events.EventTypes;
import com.sparta.contracts.events.ProcessVideo;
import com.sparta.contracts.events.VideoUploadCompleted;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.outbox.Outbox;
import com.sparta.platform.web.RequestIds;
import com.sparta.video.upload.RawStorage.StoredPart;
import com.sparta.video.upload.UploadAccess.Ended;
import com.sparta.video.upload.UploadAccess.Gone;
import com.sparta.video.upload.UploadAccess.Live;
import com.sparta.video.upload.UploadCredentials.EndState;
import com.sparta.video.upload.UploadStore.Prepared;
import com.sparta.video.upload.UploadStore.UploadRow;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * POST /v1/uploads/{uploadId}/complete (VID-04, §5.1, CR-24, FR-UP-16, FR-PR-02): the last call of an upload.
 *
 * <ol>
 *   <li>The credential and the upload ({@link UploadAccess}); a credential ended COMPLETED, or an upload completed
 *       but not marked yet (a crash after the commit), gets the same 202 again, with no S3 call and no second job.</li>
 *   <li>The listed parts against S3 ListParts ({@link #matchParts}): numbers 1..n, the same ETags and sizes, every
 *       part but the last at least part-min-bytes, the file size in all → else 400 PARTS_MISMATCH, with the part to
 *       send again in details.part.</li>
 *   <li>S3 CompleteMultipartUpload. When S3 knows no such upload but source.mp4 is there with the file's size, S3
 *       completed before and the transaction failed: S3 is skipped (decision D135 a).</li>
 *   <li>One transaction: the video UPLOADING → PREPARING (only from UPLOADING: a sweeper or a cancel that ended it first
 *       wins, 410), the uploads row deleted, processing_jobs attempt 1 QUEUED, the outbox's process.video (queue
 *       sparta-jobs) and video.upload_completed (Notification). The vendor never waits for the broker.</li>
 *   <li>After the commit the credential is ended COMPLETED: for 10 minutes it can only repeat this call.</li>
 * </ol>
 *
 * <p>Metric {@code video_upload_completed_total{result}}: completed, repeated, or the refusal's code.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class CompleteService {

    /** One part of CompleteUploadRequest (video-api.yaml); any value may be missing in what the browser sends. */
    public record PartListed(Integer partNumber, String etag, Long sizeBytes) {
    }

    /** CompleteUploadRequest. */
    public record CompleteUploadRequest(List<PartListed> parts) {
    }

    /** VideoStatus. */
    public record VideoStatus(UUID videoId, String status) {
    }

    /** Prometheus shows it as video_upload_completed_total. */
    static final String METRIC = "video.upload.completed";
    static final String PREPARING = "PREPARING";
    static final String DELETING = "DELETING";
    static final int MAX_ETAG = 100;
    static final int FIRST_ATTEMPT = 1;

    private static final Logger log = LoggerFactory.getLogger(CompleteService.class);

    private final UploadAccess access;
    private final UploadStore store;
    private final RawStorage storage;
    private final UploadCredentials credentials;
    private final Outbox outbox;
    private final TransactionTemplate transaction;
    private final UploadProperties settings;
    private final MeterRegistry meters;

    public CompleteService(UploadAccess access, UploadStore store, RawStorage storage, UploadCredentials credentials,
            Outbox outbox, PlatformTransactionManager transactions, UploadProperties settings, MeterRegistry meters) {
        this.access = access;
        this.store = store;
        this.storage = storage;
        this.credentials = credentials;
        this.outbox = outbox;
        this.transaction = new TransactionTemplate(transactions);
        this.settings = settings;
        this.meters = meters;
    }

    /** POST /v1/uploads/{uploadId}/complete. */
    public VideoStatus complete(String credential, UUID uploadId, CompleteUploadRequest request) {
        try {
            return switch (access.open(credential, uploadId, false)) {
                case Ended ended when ended.state() == EndState.COMPLETED -> repeated(ended.videoId(), null);
                case Ended ended -> throw new SpartaException(ErrorCode.UPLOAD_ENDED);
                case Gone gone when gone.videoStatus() == null -> throw new SpartaException(ErrorCode.UPLOAD_NOT_FOUND);
                case Gone gone -> repeated(gone.videoId(), UploadCredentials.hash(credential));
                case Live live when live.row().pausedManually() ->
                    throw new SpartaException(ErrorCode.UPLOAD_NOT_ACTIVE);
                case Live live -> completed(live.row(), request);
            };
        } catch (SpartaException e) {
            meters.counter(METRIC, "result", e.code().name().toLowerCase(Locale.ROOT)).increment();
            throw e;
        }
    }

    private VideoStatus completed(UploadRow upload, CompleteUploadRequest request) {
        List<PartListed> listed = checkRequest(request);
        try {
            List<StoredPart> parts = matchParts(listed, storage.storedParts(upload.videoId(), upload.s3UploadId()),
                    upload.fileSize(), settings.partMinBytes());
            storage.complete(upload.videoId(), upload.s3UploadId(), parts);
        } catch (SpartaException e) {
            if (e.code() != ErrorCode.UPLOAD_NOT_FOUND || !alreadyJoined(upload)) {
                throw e;
            }
        }
        Optional<Prepared> prepared = transaction.execute(status -> prepare(upload));
        if (prepared == null || prepared.isEmpty()) {   // another complete of the same upload committed first
            return repeated(upload.videoId(), upload.credentialHash());
        }
        endCredential(upload.videoId(), upload.credentialHash());
        meters.counter(METRIC, "result", "completed").increment();
        log.atInfo().addKeyValue("event", "upload.completed").addKeyValue("videoId", upload.videoId())
                .addKeyValue("uploadId", upload.uploadId()).addKeyValue("parts", listed.size())
                .addKeyValue("requestId", MDC.get(RequestIds.MDC_KEY)).log("upload.completed");
        return new VideoStatus(upload.videoId(), PREPARING);
    }

    /** D135 a: S3 completed, then the transaction failed; source.mp4 is there with the declared size. */
    private boolean alreadyJoined(UploadRow upload) {
        return storage.sourceSize(upload.videoId()) == upload.fileSize();
    }

    /** The transaction; empty when the video is no longer UPLOADING. */
    private Optional<Prepared> prepare(UploadRow upload) {
        Optional<Prepared> prepared = store.markPreparing(upload.videoId());
        if (prepared.isEmpty()) {
            if (!PREPARING.equals(store.videoStatus(upload.videoId()).orElse(null))) {
                throw new SpartaException(ErrorCode.UPLOAD_ENDED);   // the sweeper or a cancel ended it first
            }
            return prepared;
        }
        store.deleteUpload(upload.uploadId());
        UUID jobId = Ids.newId();
        store.insertJob(jobId, upload.videoId(), FIRST_ATTEMPT);
        long version = prepared.get().version();
        outbox.add(EventTypes.PROCESS_VIDEO, upload.videoId(), version, new ProcessVideo(jobId, upload.videoId(),
                FIRST_ATTEMPT, RawStorage.sourceKey(upload.videoId()),
                RawStorage.thumbnailKey(upload.videoId(), upload.thumbnailExt()), requestId()));
        outbox.add(EventTypes.VIDEO_UPLOAD_COMPLETED, upload.videoId(), version,
                new VideoUploadCompleted(upload.videoId(), upload.vendorId(), prepared.get().title()));
        return prepared;
    }

    /** The same reply again (CR-24); marks the credential when a crash left it unmarked. */
    private VideoStatus repeated(UUID videoId, String credentialHash) {
        if (credentialHash != null) {
            endCredential(videoId, credentialHash);
        }
        meters.counter(METRIC, "result", "repeated").increment();
        String status = DELETING.equals(store.videoStatus(videoId).orElse(null)) ? DELETING : PREPARING;
        return new VideoStatus(videoId, status);
    }

    private void endCredential(UUID videoId, String credentialHash) {
        try {
            credentials.end(credentialHash, EndState.COMPLETED);
        } catch (RuntimeException e) {   // Redis down: the row is gone, so a repeat still answers 202 (Gone)
            log.atWarn().addKeyValue("event", "upload.credential_not_ended").addKeyValue("videoId", videoId)
                    .log("upload.credential_not_ended: a repeat still gets the same reply");
        }
    }

    private static UUID requestId() {
        String id = MDC.get(RequestIds.MDC_KEY);
        try {
            return id == null ? null : UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** The request's shape (video-api.yaml): 1..10000 parts, each with a number 1..10000 once, an ETag and a size. */
    static List<PartListed> checkRequest(CompleteUploadRequest request) {
        List<PartListed> parts = request == null ? null : request.parts();
        if (parts == null || parts.isEmpty() || parts.size() > UploadProperties.MAX_PARTS) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "parts");
        }
        Set<Integer> numbers = new HashSet<>();
        for (int i = 0; i < parts.size(); i++) {
            PartListed part = parts.get(i);
            String at = "parts[" + i + "]";
            if (part == null) {
                throw new SpartaException(ErrorCode.FIELD_INVALID, at);
            }
            if (part.partNumber() == null || part.partNumber() < 1 || part.partNumber() > UploadProperties.MAX_PARTS
                    || !numbers.add(part.partNumber())) {
                throw new SpartaException(ErrorCode.FIELD_INVALID, at + ".partNumber");
            }
            if (part.etag() == null || part.etag().isBlank() || part.etag().length() > MAX_ETAG) {
                throw new SpartaException(ErrorCode.FIELD_INVALID, at + ".etag");
            }
            if (part.sizeBytes() == null || part.sizeBytes() < 1) {
                throw new SpartaException(ErrorCode.FIELD_INVALID, at + ".sizeBytes");
            }
        }
        return parts;
    }

    /**
     * The listed parts against what S3 has (§5.1): in number order 1..n, each stored with the same ETag (quotes and
     * case aside) and size, each but the last at least part-min-bytes; their sizes add up to the file size. The first
     * part that breaks a rule is details.part of PARTS_MISMATCH (the browser sends it again); a wrong total has none.
     * Parts S3 has beyond n are left out: S3 drops them at the complete.
     *
     * @return S3's parts 1..n, for CompleteMultipartUpload
     */
    static List<StoredPart> matchParts(List<PartListed> listed, List<StoredPart> stored, long fileSize,
            long partMinBytes) {
        List<PartListed> sorted = listed.stream().sorted(Comparator.comparing(PartListed::partNumber)).toList();
        Map<Integer, StoredPart> byNumber = stored.stream()
                .collect(Collectors.toMap(StoredPart::partNumber, Function.identity(), (a, b) -> b));
        long total = 0;
        for (int i = 0; i < sorted.size(); i++) {
            int number = i + 1;
            PartListed part = sorted.get(i);
            StoredPart s3 = byNumber.get(number);
            boolean last = i == sorted.size() - 1;
            if (part.partNumber() != number || s3 == null || !sameEtag(part.etag(), s3.etag())
                    || s3.sizeBytes() != part.sizeBytes() || (!last && s3.sizeBytes() < partMinBytes)) {
                throw mismatch(Map.of("part", number));
            }
            total += s3.sizeBytes();
        }
        if (total != fileSize) {
            throw mismatch(Map.of());
        }
        return sorted.stream().map(p -> byNumber.get(p.partNumber())).toList();
    }

    private static SpartaException mismatch(Map<String, Object> details) {
        return new SpartaException(ErrorCode.PARTS_MISMATCH, "parts", details);
    }

    static boolean sameEtag(String listed, String stored) {
        return stored != null && unquoted(listed).equalsIgnoreCase(unquoted(stored));
    }

    private static String unquoted(String etag) {
        String e = etag.strip();
        return e.length() >= 2 && e.startsWith("\"") && e.endsWith("\"") ? e.substring(1, e.length() - 1) : e;
    }
}
