package com.sparta.video.upload;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.video.upload.RawStorage.PresignedPut;
import com.sparta.video.upload.RawStorage.StoredPart;
import com.sparta.video.upload.UploadAccess.Ended;
import com.sparta.video.upload.UploadAccess.Gone;
import com.sparta.video.upload.UploadAccess.Live;
import com.sparta.video.upload.UploadCredentials.EndState;
import com.sparta.video.upload.UploadStore.UploadRow;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * The part URLs and the upload's state (VID-03, §5.1, CR-02, CR-24, FR-UP-08, FR-UP-12, FR-UP-22, A-12). Both calls
 * bring the upload credential ({@link UploadAccess}), never the JWT.
 *
 * <p>Part URLs: the upload must be running and not paused by hand; then the part rules ({@link #checkParts}), one
 * presigned UploadPart URL per part, and the heartbeat (uploads.last_activity_at = now; the credential was extended to
 * 900 s by the check). Safe to repeat: a part asked again gets a new URL. Metric {@code video_part_urls_total} (URLs
 * handed out).
 *
 * <p>State: never extends the credential. A running upload: S3 ListParts (the truth), UPLOADING or PAUSED, and when the
 * sweeper would end it (paused + 20 min, or the last activity + 10 min). An ended one (decision D131 a): its state from
 * the credential, the whole file as stored for COMPLETED, nothing for CANCELLED and ENDED; no S3 call.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class PartUrlService {

    /** One part of PartUrlsRequest (video-api.yaml); either value may be missing in what the browser sends. */
    public record PartAsked(Integer partNumber, Long sizeBytes) {
    }

    /** PartUrlsRequest. */
    public record PartUrlsRequest(List<PartAsked> parts) {
    }

    /** One URL of PartUrls. toString never shows it. */
    public record PartUrl(int partNumber, String url, long expiresInSec) {

        @Override
        public String toString() {
            return "PartUrl[partNumber=" + partNumber + ", url=<hidden>]";
        }
    }

    /** PartUrls. */
    public record PartUrls(List<PartUrl> urls, long uploadCredentialIdleTtlSec) {
    }

    /** UploadState (video-api.yaml). partsStored: the part numbers S3 has, to resume without sending them again. */
    public record UploadState(UUID uploadId, String status, long bytesStored, List<Integer> partsStored,
            Instant pausedAt, Instant autoDeleteAt) {
    }

    /** Prometheus shows it as video_part_urls_total. */
    static final String METRIC = "video.part_urls";
    static final String UPLOADING = "UPLOADING";
    static final String PAUSED = "PAUSED";

    private final UploadAccess access;
    private final UploadStore store;
    private final RawStorage storage;
    private final UploadProperties settings;
    private final MeterRegistry meters;

    public PartUrlService(UploadAccess access, UploadStore store, RawStorage storage, UploadProperties settings,
            MeterRegistry meters) {
        this.access = access;
        this.store = store;
        this.storage = storage;
        this.settings = settings;
        this.meters = meters;
    }

    /** POST /v1/uploads/{uploadId}/part-urls. */
    public PartUrls partUrls(String credential, UUID uploadId, PartUrlsRequest request) {
        UploadRow upload = access.active(credential, uploadId);
        List<PartAsked> parts = checkParts(request == null ? null : request.parts(), upload.fileSize(), settings);
        List<PartUrl> urls = parts.stream().map(part -> {
            PresignedPut put = storage.partPut(upload.videoId(), upload.s3UploadId(), part.partNumber(),
                    part.sizeBytes());
            return new PartUrl(part.partNumber(), put.url(), put.expiresInSec());
        }).toList();
        if (!store.touchActivity(uploadId)) {
            throw new SpartaException(ErrorCode.UPLOAD_ENDED);   // the sweeper or a cancel ended it meanwhile
        }
        meters.counter(METRIC).increment(urls.size());
        return new PartUrls(urls, settings.credentialIdle().toSeconds());
    }

    /** GET /v1/uploads/{uploadId}. */
    public UploadState state(String credential, UUID uploadId) {
        return switch (access.open(credential, uploadId, false)) {
            case Live live -> running(live.row());
            case Ended ended -> ended(uploadId, ended.videoId(), ended.state());
            case Gone gone when gone.videoStatus() == null -> throw new SpartaException(ErrorCode.UPLOAD_NOT_FOUND);
            case Gone gone -> ended(uploadId, gone.videoId(), EndState.COMPLETED);   // completed, not marked yet
        };
    }

    /** A running upload's state from S3 ListParts; also the reply of pause and resume (VID-05). */
    UploadState running(UploadRow upload) {
        List<StoredPart> stored = storage.storedParts(upload.videoId(), upload.s3UploadId());
        long bytes = stored.stream().mapToLong(StoredPart::sizeBytes).sum();
        List<Integer> numbers = stored.stream().map(StoredPart::partNumber).toList();
        boolean paused = upload.pausedManually();
        Instant autoDelete = paused ? upload.pausedAt().plus(settings.manualPauseLife())
                : upload.lastActivityAt().plus(settings.networkSilence());
        return new UploadState(upload.uploadId(), paused ? PAUSED : UPLOADING, bytes, numbers,
                paused ? upload.pausedAt() : null, autoDelete);
    }

    private UploadState ended(UUID uploadId, UUID videoId, EndState state) {
        long bytes = state == EndState.COMPLETED ? store.fileSize(videoId).orElse(0L) : 0;
        return new UploadState(uploadId, state.name(), bytes, List.of(), null, null);
    }

    /**
     * The part rules (CR-02, decision D130 a), the first broken one is the reply:
     *
     * <ol>
     *   <li>1 to max-parallel-parts (4) parts, no part number twice → else FIELD_INVALID parts.</li>
     *   <li>Each part number 1 to {@value UploadProperties#MAX_PARTS} → else PART_NUMBER_INVALID; a size → else
     *       FIELD_INVALID.</li>
     *   <li>Each size at most part-max-bytes and at most the whole file → else PART_SIZE_INVALID.</li>
     *   <li>A size under part-min-bytes only for the last part: Video can't know which one the browser will make last,
     *       so it is allowed only once per request, as its highest part number → else PART_SIZE_INVALID. Complete
     *       (VID-04) checks the sizes S3 really has.</li>
     * </ol>
     */
    static List<PartAsked> checkParts(List<PartAsked> parts, long fileSize, UploadProperties settings) {
        if (parts == null || parts.isEmpty() || parts.size() > settings.maxParallelParts()) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "parts");
        }
        Set<Integer> numbers = new HashSet<>();
        int highest = 0;
        for (int i = 0; i < parts.size(); i++) {
            PartAsked part = parts.get(i);
            if (part == null) {
                throw new SpartaException(ErrorCode.FIELD_INVALID, "parts[" + i + "]");
            }
            if (part.partNumber() == null || part.partNumber() < 1 || part.partNumber() > UploadProperties.MAX_PARTS) {
                throw new SpartaException(ErrorCode.PART_NUMBER_INVALID, "parts[" + i + "].partNumber");
            }
            if (!numbers.add(part.partNumber())) {
                throw new SpartaException(ErrorCode.FIELD_INVALID, "parts");
            }
            if (part.sizeBytes() == null || part.sizeBytes() < 1) {
                throw new SpartaException(ErrorCode.FIELD_INVALID, "parts[" + i + "].sizeBytes");
            }
            if (part.sizeBytes() > settings.partMaxBytes() || part.sizeBytes() > fileSize) {
                throw new SpartaException(ErrorCode.PART_SIZE_INVALID, "parts[" + i + "].sizeBytes");
            }
            highest = Math.max(highest, part.partNumber());
        }
        for (int i = 0; i < parts.size(); i++) {
            PartAsked part = parts.get(i);
            if (part.sizeBytes() < settings.partMinBytes() && part.partNumber() != highest) {
                throw new SpartaException(ErrorCode.PART_SIZE_INVALID, "parts[" + i + "].sizeBytes");
            }
        }
        return parts;
    }
}
