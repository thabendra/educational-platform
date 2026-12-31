package com.sparta.video.delete;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import com.sparta.video.processing.MediaFiles;
import com.sparta.video.upload.RawStorage;

import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;

/**
 * The CloudFront invalidation of a deleted video's files (VID-16, D172 a, §8.11): /streams/{id}/* and
 * /thumbnails/{id}/* on the media distribution (video.cdn.media-distribution-id), so the CDN serves no copy of them.
 * The id empty (kind and the tests: there is no CDN) skips it. Each call: 10 s, 3 attempts (the spec's resilience).
 * The caller reference is the video's, so a try again asks for the same invalidation, which CloudFront answers with
 * the one it already has. PLT-10 allows Video cloudfront:CreateInvalidation on that distribution only.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class CdnInvalidation implements AutoCloseable {

    /** video.cdn.media-distribution-id of the catalogue: empty = no CDN. */
    @ConfigurationProperties("sparta.video.cdn")
    public record Cdn(String mediaDistributionId) {
        public Cdn {
            mediaDistributionId = mediaDistributionId == null || mediaDistributionId.isBlank() ? null
                    : mediaDistributionId.strip();
        }
    }

    static final Duration CALL_TIMEOUT = Duration.ofSeconds(10);

    private static final Logger log = LoggerFactory.getLogger(CdnInvalidation.class);

    private final String distributionId;
    private final CloudFrontClient cloudFront;

    @Autowired
    public CdnInvalidation(Cdn cdn) {
        this(cdn.mediaDistributionId(), cdn.mediaDistributionId() == null ? null : CloudFrontClient.builder()
                .region(Region.AWS_GLOBAL).addPlugin(RawStorage.CLEANUP_RETRIES)
                .overrideConfiguration(c -> c.apiCallAttemptTimeout(CALL_TIMEOUT)).build());
    }

    CdnInvalidation(String distributionId, CloudFrontClient cloudFront) {
        this.distributionId = distributionId;
        this.cloudFront = cloudFront;
    }

    /** The paths of one video, as the distribution serves them (the bucket's keys with a leading slash). */
    static List<String> paths(UUID videoId) {
        return List.of("/" + MediaFiles.streamsPrefix(videoId) + "*", "/" + MediaFiles.thumbnailsPrefix(videoId) + "*");
    }

    /** True when asked (or there is no CDN); false, logged, when CloudFront kept failing. */
    public boolean invalidate(UUID videoId) {
        if (cloudFront == null) {
            return true;
        }
        List<String> paths = paths(videoId);
        try {
            cloudFront.createInvalidation(r -> r.distributionId(distributionId).invalidationBatch(b -> b
                    .callerReference("video-delete-" + videoId)
                    .paths(p -> p.quantity(paths.size()).items(paths))));
            return true;
        } catch (SdkException e) {
            log.atWarn().addKeyValue("event", "video.cdn_not_invalidated").addKeyValue("videoId", videoId)
                    .addKeyValue("error", e.getClass().getSimpleName()).log("video.cdn_not_invalidated");
            return false;
        }
    }

    @Override
    public void close() {
        if (cloudFront != null) {
            cloudFront.close();
        }
    }
}
