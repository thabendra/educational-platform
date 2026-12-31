package com.sparta.video.upload;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

import software.amazon.awssdk.awscore.retry.AwsRetryStrategy;
import software.amazon.awssdk.core.SdkPlugin;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.NoSuchUploadException;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/**
 * The raw upload in sparta-raw (VID-02, §5.1, §8.11): the browser sends the file and the thumbnail straight to S3,
 * Video only starts and ends the multipart upload and signs the URLs. The keys:
 *
 * <pre>
 *   raw/{videoId}/source.mp4                multipart, its parts through presigned UploadPart URLs (VID-03)
 *   raw/{videoId}/thumbnail.{jpg|png}       one presigned PUT
 * </pre>
 *
 * A failed or too slow S3 call is 503 SERVICE_UNAVAILABLE (S3's limits: {@link RawS3}). The presigned URLs are secrets
 * for their life: never logged.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class RawStorage {

    /**
     * A presigned PUT and the headers the browser must send with it. Content-Length is signed too, as the declared
     * size: the browser sets it itself (it can't be set by a script), and S3 refuses a file of another size.
     */
    public record PresignedPut(String url, Map<String, String> headers, long expiresInSec) {

        @Override
        public String toString() {
            return "PresignedPut[url=<hidden>, headers=" + headers + ", expiresInSec=" + expiresInSec + "]";
        }
    }

    /** A part S3 has stored (ListParts): its number, ETag and size. */
    public record StoredPart(int partNumber, String etag, long sizeBytes) {
    }

    static final String SOURCE_TYPE = "video/mp4";

    private static final Logger log = LoggerFactory.getLogger(RawStorage.class);

    private final S3Client s3;
    private final S3Presigner presigner;
    private final String bucket;
    private final Duration urlTtl;
    private final Duration completeTimeout;

    RawStorage(S3Client s3, S3Presigner presigner, RawS3.Settings s3Settings, UploadProperties settings) {
        this.s3 = s3;
        this.presigner = presigner;
        this.bucket = s3Settings.rawBucket();
        this.urlTtl = settings.partUrlTtl();
        this.completeTimeout = s3Settings.completeAttemptTimeout();
    }

    public static String sourceKey(UUID videoId) {
        return "raw/" + videoId + "/source.mp4";
    }

    public static String thumbnailKey(UUID videoId, String extension) {
        return "raw/" + videoId + "/thumbnail." + extension;
    }

    /** CreateMultipartUpload of the video's source.mp4: S3's upload id. */
    public String start(UUID videoId) {
        try {
            return s3.createMultipartUpload(r -> r.bucket(bucket).key(sourceKey(videoId)).contentType(SOURCE_TYPE))
                    .uploadId();
        } catch (SdkException e) {
            throw new SpartaException(ErrorCode.SERVICE_UNAVAILABLE, null, null, e);
        }
    }

    /** The attempts of an abort, the first one included (VID-05 resilience: "3 for abort"). */
    static final int ABORT_ATTEMPTS = 3;

    /**
     * This request only: 3 attempts instead of the client's video.s3.max-attempts (decision D139 a); the clean-ups'
     * "3 tries" (the abort, VID-05; the deletes of a rejected or failed video, VID-07).
     */
    public static final SdkPlugin CLEANUP_RETRIES = config -> config.overrideConfiguration(c -> c.retryStrategy(
            AwsRetryStrategy.standardRetryStrategy().toBuilder().maxAttempts(ABORT_ATTEMPTS).build()));

    /**
     * AbortMultipartUpload, with {@value #ABORT_ATTEMPTS} attempts; true when it is gone (an upload S3 doesn't know is
     * gone too). A failure is only logged: the bucket's lifecycle rule aborts unfinished uploads after 1 day (§8.11).
     */
    public boolean abort(UUID videoId, String s3UploadId) {
        try {
            s3.abortMultipartUpload(r -> r.bucket(bucket).key(sourceKey(videoId)).uploadId(s3UploadId)
                    .overrideConfiguration(o -> o.addPlugin(CLEANUP_RETRIES)));
            return true;
        } catch (NoSuchUploadException e) {
            return true;
        } catch (SdkException e) {
            log.atWarn().addKeyValue("event", "upload.abort_failed").addKeyValue("videoId", videoId)
                    .addKeyValue("error", e.getClass().getSimpleName())
                    .log("upload.abort_failed: the lifecycle rule removes the parts within 1 day");
            return false;
        }
    }

    /**
     * Deletes a video's raw files (a FAILED video, VID-07): source.mp4 and both possible thumbnails, by their keys, in
     * one call with 3 attempts. Video may not list sparta-raw, and the thumbnail's extension left with the uploads row,
     * so both are named; a key that isn't there counts as deleted (decision D145 a). False when S3 kept failing.
     */
    public boolean deleteRaw(UUID videoId) {
        List<software.amazon.awssdk.services.s3.model.ObjectIdentifier> keys = java.util.stream.Stream.of(
                sourceKey(videoId), thumbnailKey(videoId, "jpg"), thumbnailKey(videoId, "png"))
                .map(key -> software.amazon.awssdk.services.s3.model.ObjectIdentifier.builder().key(key).build())
                .toList();
        try {
            var reply = s3.deleteObjects(r -> r.bucket(bucket).delete(d -> d.objects(keys).quiet(true))
                    .overrideConfiguration(o -> o.addPlugin(CLEANUP_RETRIES)));
            if (reply.hasErrors() && !reply.errors().isEmpty()) {
                log.atWarn().addKeyValue("event", "video.raw_not_deleted").addKeyValue("videoId", videoId)
                        .addKeyValue("error", reply.errors().getFirst().code()).log("video.raw_not_deleted");
                return false;
            }
            return true;
        } catch (SdkException e) {
            log.atWarn().addKeyValue("event", "video.raw_not_deleted").addKeyValue("videoId", videoId)
                    .addKeyValue("error", e.getClass().getSimpleName()).log("video.raw_not_deleted");
            return false;
        }
    }

    /**
     * Deletes the raw thumbnail (a cancel, VID-05); true when it is gone (S3 answers the same for a key that never
     * was). A failure is only logged (decision D140 a): the upload ends anyway, and the raw cleanup (VID-22) removes
     * what is left.
     */
    public boolean deleteThumbnail(UUID videoId, String extension) {
        try {
            s3.deleteObject(r -> r.bucket(bucket).key(thumbnailKey(videoId, extension)));
            return true;
        } catch (SdkException e) {
            log.atWarn().addKeyValue("event", "upload.thumbnail_not_deleted").addKeyValue("videoId", videoId)
                    .addKeyValue("error", e.getClass().getSimpleName())
                    .log("upload.thumbnail_not_deleted: the raw cleanup removes it");
            return false;
        }
    }

    /**
     * A presigned UploadPart URL for one part of the source (VID-03): this upload, this part number, and its declared
     * size signed as Content-Length (decision D133 a), so S3 refuses a part of another size. It lives
     * video.upload.part-url-ttl-sec. Asked again for the same number, it is a new URL; S3 keeps the last part sent.
     */
    public PresignedPut partPut(UUID videoId, String s3UploadId, int partNumber, long sizeBytes) {
        try {
            var signed = presigner.presignUploadPart(p -> p.signatureDuration(urlTtl).uploadPartRequest(r -> r
                    .bucket(bucket).key(sourceKey(videoId)).uploadId(s3UploadId).partNumber(partNumber)
                    .contentLength(sizeBytes)));
            return new PresignedPut(signed.url().toString(), Map.of(), urlTtl.toSeconds());
        } catch (SdkException e) {
            throw new SpartaException(ErrorCode.SERVICE_UNAVAILABLE, null, null, e);
        }
    }

    /**
     * The parts S3 has stored for the upload, in part-number order: S3 is the source of truth (§5.1). Every page (1,000
     * parts each, up to 10,000). An upload S3 doesn't know (aborted) is UPLOAD_NOT_FOUND.
     */
    public List<StoredPart> storedParts(UUID videoId, String s3UploadId) {
        try {
            return s3.listPartsPaginator(r -> r.bucket(bucket).key(sourceKey(videoId)).uploadId(s3UploadId)).parts()
                    .stream().map(part -> new StoredPart(part.partNumber(), part.eTag(), part.size()))
                    .sorted(Comparator.comparingInt(StoredPart::partNumber)).toList();
        } catch (NoSuchUploadException e) {
            throw new SpartaException(ErrorCode.UPLOAD_NOT_FOUND, null, null, e);
        } catch (SdkException e) {
            throw new SpartaException(ErrorCode.SERVICE_UNAVAILABLE, null, null, e);
        }
    }

    /**
     * CompleteMultipartUpload of these parts (VID-04): S3 joins them into source.mp4. Each attempt may take
     * video.s3.complete-timeout-ms (10 s: many parts take long); the SDK tries again once, and S3 accepts a repeat of
     * the same parts. An upload S3 doesn't know is UPLOAD_NOT_FOUND (already completed, or aborted).
     */
    public void complete(UUID videoId, String s3UploadId, List<StoredPart> parts) {
        List<CompletedPart> completed = parts.stream()
                .map(p -> CompletedPart.builder().partNumber(p.partNumber()).eTag(p.etag()).build()).toList();
        try {
            s3.completeMultipartUpload(r -> r.bucket(bucket).key(sourceKey(videoId)).uploadId(s3UploadId)
                    .multipartUpload(m -> m.parts(completed))
                    .overrideConfiguration(o -> o.apiCallAttemptTimeout(completeTimeout)));
        } catch (NoSuchUploadException e) {
            throw new SpartaException(ErrorCode.UPLOAD_NOT_FOUND, null, null, e);
        } catch (SdkException e) {
            throw new SpartaException(ErrorCode.SERVICE_UNAVAILABLE, null, null, e);
        }
    }

    /**
     * The size of source.mp4 when S3 has it as one object, else -1 (decision D135 a): a complete repeated after S3
     * completed but the transaction failed finds no multipart upload any more, only the joined file.
     */
    public long sourceSize(UUID videoId) {
        try {
            Long size = s3.headObject(r -> r.bucket(bucket).key(sourceKey(videoId))).contentLength();
            return size == null ? -1 : size;
        } catch (NoSuchKeyException e) {
            return -1;
        } catch (software.amazon.awssdk.services.s3.model.S3Exception e) {
            if (e.statusCode() == 404) {
                return -1;   // HEAD has no body, so a missing key comes as a plain 404
            }
            throw new SpartaException(ErrorCode.SERVICE_UNAVAILABLE, null, null, e);
        } catch (SdkException e) {
            throw new SpartaException(ErrorCode.SERVICE_UNAVAILABLE, null, null, e);
        }
    }

    /** The thumbnail's presigned PUT, for its declared type and size; it lives video.upload.part-url-ttl-sec. */
    public PresignedPut thumbnailPut(UUID videoId, String contentType, String extension, long sizeBytes) {
        try {
            var signed = presigner.presignPutObject(p -> p.signatureDuration(urlTtl).putObjectRequest(r -> r
                    .bucket(bucket).key(thumbnailKey(videoId, extension)).contentType(contentType)
                    .contentLength(sizeBytes)));
            return new PresignedPut(signed.url().toString(), Map.of("Content-Type", contentType),
                    urlTtl.toSeconds());
        } catch (SdkException e) {
            throw new SpartaException(ErrorCode.SERVICE_UNAVAILABLE, null, null, e);
        }
    }
}
