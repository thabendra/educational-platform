package com.sparta.video.processing;

import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import com.sparta.video.upload.RawStorage;

import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * A video's files in sparta-media that the Worker made (VID-07, §8.11): streams/{videoId}/ (HLS and DASH) and
 * thumbnails/{videoId}/ (the card image). Deleted for a rejected or failed video and for a late result of one being
 * deleted, so no orphan files remain (decision D146 a: the card image too). Video may list and delete under both
 * prefixes (PLT-10's MediaList and MediaDelete).
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class MediaFiles {

    /** video.s3.media-bucket of the catalogue: sparta-media; on AWS sparta-media-&lt;account id&gt;. */
    @ConfigurationProperties("sparta.video.s3")
    public record Bucket(String mediaBucket) {

        public Bucket {
            if (mediaBucket == null || mediaBucket.isBlank()) {
                throw new IllegalArgumentException("setting sparta.video.s3.media-bucket must be set");
            }
            mediaBucket = mediaBucket.strip();
        }
    }

    /** S3's most keys in one DeleteObjects. */
    static final int DELETE_BATCH = 1000;

    private static final Logger log = LoggerFactory.getLogger(MediaFiles.class);

    private final S3Client s3;
    private final String bucket;

    public MediaFiles(S3Client s3, Bucket bucket) {
        this.s3 = s3;
        this.bucket = bucket.mediaBucket();
    }

    public static String streamsPrefix(UUID videoId) {
        return "streams/" + videoId + "/";
    }

    public static String thumbnailsPrefix(UUID videoId) {
        return "thumbnails/" + videoId + "/";
    }

    /**
     * Deletes everything under both prefixes, in batches of {@value #DELETE_BATCH}, each call with 3 attempts. True
     * when nothing is left (also when there was nothing); false, logged, when S3 kept failing.
     */
    public boolean deleteVideo(UUID videoId) {
        try {
            for (String prefix : List.of(streamsPrefix(videoId), thumbnailsPrefix(videoId))) {
                if (!deletePrefix(prefix)) {
                    return notDeleted(videoId, "a key was not deleted");
                }
            }
            return true;
        } catch (SdkException e) {
            return notDeleted(videoId, e.getClass().getSimpleName());
        }
    }

    private boolean deletePrefix(String prefix) {
        List<ObjectIdentifier> keys = s3.listObjectsV2Paginator(r -> r.bucket(bucket).prefix(prefix)
                .overrideConfiguration(o -> o.addPlugin(RawStorage.CLEANUP_RETRIES))).contents().stream()
                .map(S3Object::key).map(key -> ObjectIdentifier.builder().key(key).build()).toList();
        for (int from = 0; from < keys.size(); from += DELETE_BATCH) {
            List<ObjectIdentifier> batch = keys.subList(from, Math.min(keys.size(), from + DELETE_BATCH));
            var reply = s3.deleteObjects(r -> r.bucket(bucket).delete(d -> d.objects(batch).quiet(true))
                    .overrideConfiguration(o -> o.addPlugin(RawStorage.CLEANUP_RETRIES)));
            if (reply.hasErrors() && !reply.errors().isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private static boolean notDeleted(UUID videoId, String error) {
        log.atWarn().addKeyValue("event", "video.media_not_deleted").addKeyValue("videoId", videoId)
                .addKeyValue("error", error).log("video.media_not_deleted");
        return false;
    }
}
