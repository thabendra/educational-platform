package com.sparta.worker.thumbnail;

import java.io.IOException;
import java.util.Optional;
import java.util.OptionalLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.sparta.contracts.events.ProcessVideo;
import com.sparta.contracts.events.ProcessingResult.Reason;
import com.sparta.worker.job.JobSteps;
import com.sparta.worker.job.MediaStore;

/**
 * The thumbnail step (WRK-04), done first because it is cheap: a bad thumbnail rejects the job before any encoding.
 *
 * <pre>
 * HEAD the job's raw/{videoId}/thumbnail.jpg|png        404           → THUMBNAIL_MISSING (never uploaded)
 *   larger than video.upload.thumbnail-max-bytes (2 MB)                → THUMBNAIL_INVALID, not even downloaded
 * GET (checked, at most that size + 1 byte)               gone / larger → THUMBNAIL_MISSING / THUMBNAIL_INVALID
 * {@link ThumbnailImage}: the standard card JPG                         → THUMBNAIL_INVALID when it refuses
 * PUT thumbnails/{videoId}/1.jpg (image/jpeg, kept a year)              → the key, for meta.json
 * </pre>
 *
 * The size limit is Video's upload setting (D90): the browser, Video and the Worker check the same number. An S3
 * error is thrown: the try fails and the job comes back.
 */
@Component
public class Thumbnail {

    private static final Logger log = LoggerFactory.getLogger(Thumbnail.class);
    /** The first version of a video's card image (§8.11: a new image would get a new key). */
    static final int VERSION = 1;
    /** A limit above this is a mistake in the settings: the card image comes from a small picture. */
    static final int LARGEST_LIMIT = 64 * 1024 * 1024;

    private final MediaStore store;
    private final ThumbnailImage images;
    private final int maxBytes;

    public Thumbnail(MediaStore store, ThumbnailImage images,
            @Value("${sparta.video.upload.thumbnail-max-bytes}") long maxBytes) {
        if (maxBytes < 1 || maxBytes > LARGEST_LIMIT) {
            throw new IllegalArgumentException("setting sparta.video.upload.thumbnail-max-bytes must be 1 to "
                    + LARGEST_LIMIT + ", not " + maxBytes);
        }
        this.store = store;
        this.images = images;
        this.maxBytes = (int) maxBytes;
    }

    /**
     * Makes the job's card image.
     *
     * @return the key of the image in sparta-media
     * @throws JobSteps.Rejected THUMBNAIL_MISSING or THUMBNAIL_INVALID
     */
    public String make(ProcessVideo job) throws IOException, JobSteps.Rejected {
        String key = job.thumbnailKey();
        OptionalLong size = store.rawSize(key);
        if (size.isEmpty()) {
            throw new JobSteps.Rejected(Reason.THUMBNAIL_MISSING);
        }
        if (size.getAsLong() > maxBytes) {
            throw invalid(job, "larger than " + maxBytes + " bytes");
        }
        Optional<byte[]> upload = store.rawBytes(key, maxBytes);
        if (upload.isEmpty()) {
            throw new JobSteps.Rejected(Reason.THUMBNAIL_MISSING);
        }
        if (upload.get().length > maxBytes) {
            throw invalid(job, "larger than " + maxBytes + " bytes");
        }
        byte[] jpg;
        try {
            jpg = images.make(upload.get());
        } catch (ThumbnailImage.Invalid e) {
            throw invalid(job, e.getMessage());
        }
        return store.putThumbnail(job.videoId(), VERSION, jpg);
    }

    /** Why it is invalid goes to the log only; the vendor's message comes from the reason code (VID-07). */
    private static JobSteps.Rejected invalid(ProcessVideo job, String why) {
        log.atInfo().addKeyValue("event", "thumbnail.invalid").addKeyValue("jobId", job.jobId())
                .addKeyValue("videoId", job.videoId()).addKeyValue("why", why).log("thumbnail.invalid: {}", why);
        return new JobSteps.Rejected(Reason.THUMBNAIL_INVALID);
    }
}
