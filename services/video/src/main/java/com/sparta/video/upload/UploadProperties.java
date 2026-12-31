package com.sparta.video.upload;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The upload settings of contracts/config/config-catalogue.yaml that starting an upload uses (video.upload.*, VID-02,
 * BR-UP-01, CR-14, CR-02, A-12) and handing out part URLs (VID-03, CR-24). No value is written here: defaults come from
 * the catalogue, environment variables override them. A missing or wrong value stops start-up with a message naming
 * the setting.
 *
 * <ul>
 *   <li>title-max-length, description-max-length: at least 1 and at most the column (100, 5,000, V2), so a setting can
 *       only narrow them.</li>
 *   <li>thumbnail-types: the contract's two (image/jpeg, image/png); each has its key's extension.</li>
 *   <li>part-min-bytes at least S3's 5 MiB, part-max-bytes at most S3's 5 GiB, and max-file-bytes at most
 *       {@value #MAX_PARTS} parts of part-max-bytes: S3's limits for a multipart upload.</li>
 *   <li>part-url-ttl-sec at most 7 days (a presigned URL's longest life); credential-idle-sec at most the credential's
 *       whole life (credential-max-hours).</li>
 *   <li>max-parallel-parts from 1 to the contract's {@value #CONTRACT_MAX_PARALLEL} (PartUrlsRequest maxItems).</li>
 *   <li>ended-credential-ttl-sec at least 1 s and at most a day; the two auto-delete rules at least 1 minute and at most
 *       a day.</li>
 * </ul>
 *
 * @param maxFileBytes         the largest video file (4 GB)
 * @param titleMaxLength       the title's longest length in characters
 * @param descriptionMaxLength the description's longest length in characters
 * @param thumbnailMaxBytes    the largest thumbnail (2 MB)
 * @param thumbnailTypes       the thumbnail's content types
 * @param acceptedHeights      the exact heights a video may have (landscape)
 * @param partMinBytes         the smallest part, except the last
 * @param partMaxBytes         the largest part
 * @param partUrlTtlSec        a presigned URL's life (part and thumbnail)
 * @param credentialIdleSec    the credential's life after its last use
 * @param credentialMaxHours   the credential's longest life after it was issued
 * @param maxParallelParts     the most part URLs one request may ask for (VID-03)
 * @param endedCredentialTtlSec an ended credential's life: it can only hear the result again (CR-24)
 * @param manualPauseDeleteMin  a manual pause's life before the sweeper ends the upload (FR-UP-11)
 * @param networkSilentDeleteMin the silence (no part-URL request) before the sweeper ends the upload (FR-UP-12)
 */
@ConfigurationProperties("sparta.video.upload")
public record UploadProperties(Long maxFileBytes, Integer titleMaxLength, Integer descriptionMaxLength,
        Long thumbnailMaxBytes, List<String> thumbnailTypes, List<Integer> acceptedHeights, Long partMinBytes,
        Long partMaxBytes, Integer partUrlTtlSec, Integer credentialIdleSec, Integer credentialMaxHours,
        Integer maxParallelParts, Integer endedCredentialTtlSec, Integer manualPauseDeleteMin,
        Integer networkSilentDeleteMin, Integer sweeperIntervalSec) {

    /** S3's most parts in one multipart upload. */
    public static final int MAX_PARTS = 10_000;

    /** PartUrlsRequest's maxItems (video-api.yaml). */
    static final int CONTRACT_MAX_PARALLEL = 4;

    /** The columns' lengths (V2). */
    static final int TITLE_COLUMN = 100;
    static final int DESCRIPTION_COLUMN = 5_000;

    /** The contract's thumbnail types (StartUploadRequest) and their keys' extensions (raw/{videoId}/thumbnail.*). */
    static final Map<String, String> THUMBNAIL_EXTENSIONS = Map.of("image/jpeg", "jpg", "image/png", "png");

    private static final long MIB = 1024L * 1024;
    private static final long S3_PART_MIN = 5 * MIB;
    private static final long S3_PART_MAX = 5 * 1024 * MIB;
    private static final int PRESIGN_MAX_SEC = 7 * 24 * 3600;
    private static final int DAY_SEC = 24 * 3600;
    private static final int DAY_MIN = 24 * 60;
    private static final int MINUTE_SEC = 60;

    public UploadProperties {
        between("title-max-length", titleMaxLength, 1, TITLE_COLUMN);
        between("description-max-length", descriptionMaxLength, 1, DESCRIPTION_COLUMN);
        between("thumbnail-max-bytes", thumbnailMaxBytes, 1, Long.MAX_VALUE);
        thumbnailTypes = thumbnailTypes(thumbnailTypes);
        acceptedHeights = heights(acceptedHeights);
        between("part-min-bytes", partMinBytes, S3_PART_MIN, S3_PART_MAX);
        between("part-max-bytes", partMaxBytes, partMinBytes, S3_PART_MAX);
        between("max-file-bytes", maxFileBytes, 1, partMaxBytes * MAX_PARTS);
        between("part-url-ttl-sec", partUrlTtlSec, 1, PRESIGN_MAX_SEC);
        between("credential-max-hours", credentialMaxHours, 1, Integer.MAX_VALUE / 3600);
        between("credential-idle-sec", credentialIdleSec, 1, credentialMaxHours * 3600L);
        between("max-parallel-parts", maxParallelParts, 1, CONTRACT_MAX_PARALLEL);
        between("ended-credential-ttl-sec", endedCredentialTtlSec, 1, DAY_SEC);
        between("manual-pause-delete-min", manualPauseDeleteMin, 1, DAY_MIN);
        between("network-silent-delete-min", networkSilentDeleteMin, 1, DAY_MIN);
        between("sweeper-interval-sec", sweeperIntervalSec, 1, MINUTE_SEC);
        if (MINUTE_SEC % sweeperIntervalSec != 0) {
            // The jobs library runs by cron (PLT-07): only an interval that divides a minute is a fixed rate.
            throw new IllegalArgumentException("setting sparta.video.upload.sweeper-interval-sec must divide 60"
                    + " (1, 2, 3, 4, 5, 6, 10, 12, 15, 20, 30 or 60), not " + sweeperIntervalSec);
        }
    }

    /** The sweeper's cron (decision D141 a): 60 → each minute at :00; 30 → at :00 and :30; and so on. */
    public String sweeperCron() {
        return sweeperIntervalSec == MINUTE_SEC ? "0 * * * * *" : "*/" + sweeperIntervalSec + " * * * * *";
    }

    public Duration partUrlTtl() {
        return Duration.ofSeconds(partUrlTtlSec);
    }

    public Duration credentialIdle() {
        return Duration.ofSeconds(credentialIdleSec);
    }

    public Duration credentialMaxAge() {
        return Duration.ofHours(credentialMaxHours);
    }

    public Duration endedCredentialTtl() {
        return Duration.ofSeconds(endedCredentialTtlSec);
    }

    public Duration manualPauseLife() {
        return Duration.ofMinutes(manualPauseDeleteMin);
    }

    public Duration networkSilence() {
        return Duration.ofMinutes(networkSilentDeleteMin);
    }

    private static void between(String key, Number value, long min, long max) {
        if (value == null || value.longValue() < min || value.longValue() > max) {
            throw new IllegalArgumentException("setting sparta.video.upload." + key + " must be from " + min + " to "
                    + max + ", not " + value);
        }
    }

    private static List<String> thumbnailTypes(List<String> types) {
        if (types == null || types.isEmpty()) {
            throw new IllegalArgumentException("setting sparta.video.upload.thumbnail-types must list at least one");
        }
        List<String> clean = types.stream().map(type -> type == null ? "" : type.strip()).toList();
        for (String type : clean) {
            if (!THUMBNAIL_EXTENSIONS.containsKey(type)) {
                throw new IllegalArgumentException("setting sparta.video.upload.thumbnail-types: " + type
                        + " is not one of the contract's (image/jpeg, image/png)");
            }
        }
        if (new HashSet<>(clean).size() != clean.size()) {
            throw new IllegalArgumentException("setting sparta.video.upload.thumbnail-types lists a type twice");
        }
        return clean;
    }

    private static List<Integer> heights(List<Integer> heights) {
        if (heights == null || heights.isEmpty()) {
            throw new IllegalArgumentException("setting sparta.video.upload.accepted-heights must list at least one");
        }
        for (Integer height : heights) {
            if (height == null || height < 1) {
                throw new IllegalArgumentException("setting sparta.video.upload.accepted-heights must hold heights of"
                        + " at least 1, not " + height);
            }
        }
        if (new HashSet<>(heights).size() != heights.size()) {
            throw new IllegalArgumentException("setting sparta.video.upload.accepted-heights lists a height twice");
        }
        return List.copyOf(heights);
    }
}
