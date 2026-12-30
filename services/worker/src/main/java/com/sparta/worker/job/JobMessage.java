package com.sparta.worker.job;

import java.util.UUID;

import com.sparta.contracts.events.ProcessVideo;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads a sparta-jobs message body into the generated {@link ProcessVideo} (WRK-01 input validation). A work-queue
 * message has no envelope: the body is the payload. A field a newer sender adds is ignored (NFR-CO-08); a missing or
 * wrong field makes the message malformed:
 * <ul>
 *   <li>jobId and videoId are UUIDs, attempt is 1 to 3 (events.yaml);</li>
 *   <li>the keys are this video's own raw files, and no other key is accepted: {@code raw/{videoId}/source.mp4} and
 *       {@code raw/{videoId}/thumbnail.jpg} or {@code .png}. The bucket is the Worker's setting, never the
 *       message's.</li>
 * </ul>
 */
public final class JobMessage {

    static final int MAX_ATTEMPT = 3;

    private static final JsonMapper JSON = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private JobMessage() {
    }

    /** A body that is not a valid process.video message; it is left on the queue (its DLQ catches it). */
    public static final class Malformed extends Exception {

        Malformed(String reason) {
            super(reason);
        }
    }

    /**
     * @return the message, its keys checked
     * @throws Malformed with the reason (field names only, never the body)
     */
    public static ProcessVideo read(String body) throws Malformed {
        ProcessVideo job;
        try {
            job = JSON.readValue(body, ProcessVideo.class);
        } catch (JacksonException e) {
            // Jackson's own message quotes the bad value: only its kind is kept.
            throw new Malformed("not a process.video message (" + e.getClass().getSimpleName() + ")");
        }
        if (job == null || job.jobId() == null || job.videoId() == null) {
            throw new Malformed("jobId and videoId are required");
        }
        if (job.attempt() < 1 || job.attempt() > MAX_ATTEMPT) {
            throw new Malformed("attempt must be 1 to " + MAX_ATTEMPT);
        }
        if (!rawKey(job.videoId()).equals(job.rawKey())) {
            throw new Malformed("rawKey must be " + rawKey(job.videoId()));
        }
        String thumbnail = "raw/" + job.videoId() + "/thumbnail.";
        if (!(thumbnail + "jpg").equals(job.thumbnailKey()) && !(thumbnail + "png").equals(job.thumbnailKey())) {
            throw new Malformed("thumbnailKey must be " + thumbnail + "jpg or png");
        }
        return job;
    }

    /** {@code raw/{videoId}/source.mp4}, the one raw key of a video (VID-02). */
    public static String rawKey(UUID videoId) {
        return "raw/" + videoId + "/source.mp4";
    }
}
