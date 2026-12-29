package com.sparta.worker.job;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.sparta.worker.WorkerProperties;

import software.amazon.awssdk.core.sync.ResponseTransformer;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ChecksumMode;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * The Worker's S3 reads (WRK-01): the raw upload in sparta-raw, the done marker in sparta-media. The Worker's role may
 * list raw/ (PLT-10, D81), so a missing key is a 404, never a 403 taken for "gone".
 */
@Component
public class MediaStore {

    static final String MASTER_M3U8 = "master.m3u8";
    static final String META_JSON = "meta.json";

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
