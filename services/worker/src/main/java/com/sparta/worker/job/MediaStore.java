package com.sparta.worker.job;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.sparta.worker.WorkerProperties;
import com.sparta.worker.upload.StreamUploader;

import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.core.sync.ResponseTransformer;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ChecksumMode;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * The Worker's S3 calls: the raw upload and its thumbnail in sparta-raw (WRK-01, WRK-04), the done marker and the
 * card image in sparta-media. The Worker's role may list raw/ (PLT-10, D81), so a missing key is a 404, never a 403
 * taken for "gone".
 */
@Component
public class MediaStore {

    /** The done marker's files, as the stream upload writes them (WRK-05: master.m3u8 last). */
    static final String MASTER_M3U8 = StreamUploader.MASTER_M3U8;
    static final String META_JSON = StreamUploader.META_JSON;
    /** A versioned key never changes, so browsers and the CDN keep it a year (§8.11). */
    static final String THUMBNAIL_CACHE = "public, max-age=31536000, immutable";

    private final S3Client s3;
    private final String rawBucket;
    private final String mediaBucket;

    public MediaStore(S3Client s3, WorkerProperties settings) {
        this.s3 = s3;
        this.rawBucket = settings.s3().rawBucket();
        this.mediaBucket = settings.s3().mediaBucket();
    }

    /** {@code streams/{videoId}/<name>} in sparta-media. */
    static String streamKey(UUID videoId, String name) {
        return "streams/" + videoId + "/" + name;
    }

    /** HEAD raw/{videoId}/source.mp4: false only on 404. */
    boolean rawExists(UUID videoId) {
        return exists(rawBucket, JobMessage.rawKey(videoId));
    }

    /**
     * The done marker (§5.2): master.m3u8 and meta.json, both written last. One without the other is an unfinished
     * job, done again.
     */
    boolean doneMarker(UUID videoId) {
        return exists(mediaBucket, streamKey(videoId, MASTER_M3U8))
                && exists(mediaBucket, streamKey(videoId, META_JSON));
    }

    /** streams/{videoId}/meta.json, as text. */
    String meta(UUID videoId) {
        return s3.getObjectAsBytes(request -> request.bucket(mediaBucket).key(streamKey(videoId, META_JSON)))
                .asString(StandardCharsets.UTF_8);
    }

    /**
     * Streams raw/{videoId}/source.mp4 to {@code target}. The SDK compares S3's own checksum of the object (CRC64NVME,
     * which S3 keeps for every upload, multipart too) with the bytes as they arrive and fails on a difference; the
     * length is compared with the object's too. The ETag is no checksum here: KMS-encrypted and multipart objects
     * have no MD5 ETag (D82).
     *
     * @return false when the raw file is gone (404)
     */
    boolean download(UUID videoId, Path target) throws IOException {
        GetObjectResponse response;
        try {
            Files.deleteIfExists(target);
            response = s3.getObject(request -> request.bucket(rawBucket).key(JobMessage.rawKey(videoId))
                    .checksumMode(ChecksumMode.ENABLED), ResponseTransformer.toFile(target));
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return false;
            }
            throw e;
        }
        long size = Files.size(target);
        if (response.contentLength() != null && response.contentLength() != size) {
            throw new IOException("raw download incomplete: " + size + " of " + response.contentLength() + " bytes");
        }
        return true;
    }

    /** The size of a file in sparta-raw (HEAD), such as the job's raw/{videoId}/thumbnail.jpg; empty on 404. */
    public OptionalLong rawSize(String key) {
        try {
            Long length = s3.headObject(request -> request.bucket(rawBucket).key(key)).contentLength();
            return OptionalLong.of(length == null ? 0 : length);
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return OptionalLong.empty();
            }
            throw e;
        }
    }

    /**
     * A small file of sparta-raw in memory, checked by S3's checksum like the raw download. At most {@code maxBytes}
     * + 1 bytes are read, so a file replaced by a larger one after the HEAD shows as too large instead of filling the
     * memory.
     *
     * @return the bytes (longer than maxBytes when the file is), or empty when it is gone (404)
     */
    public Optional<byte[]> rawBytes(String key, int maxBytes) throws IOException {
        try (ResponseInputStream<GetObjectResponse> in = s3.getObject(request -> request.bucket(rawBucket).key(key)
                .checksumMode(ChecksumMode.ENABLED))) {
            byte[] bytes = in.readNBytes(maxBytes + 1);
            if (bytes.length > maxBytes) {
                in.abort();                             // the rest is not wanted: don't drain it
            }
            return Optional.of(bytes);
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return Optional.empty();
            }
            throw e;
        }
    }

    /**
     * PUTs the card image at {@code thumbnails/{videoId}/{version}.jpg} in sparta-media (WRK-04, §8.11): a JPG kept a
     * year. A try again overwrites the same key with the same image.
     *
     * @return the key, for meta.json
     */
    public String putThumbnail(UUID videoId, int version, byte[] jpg) {
        String key = "thumbnails/" + videoId + "/" + version + ".jpg";
        s3.putObject(request -> request.bucket(mediaBucket).key(key).contentType("image/jpeg")
                .cacheControl(THUMBNAIL_CACHE), RequestBody.fromBytes(jpg));
        return key;
    }

    private boolean exists(String bucket, String key) {
        try {
            s3.headObject(request -> request.bucket(bucket).key(key));
            return true;
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return false;
            }
            throw e;
        }
    }
}
