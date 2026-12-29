package com.sparta.worker.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.sparta.contracts.events.ProcessVideo;
import com.sparta.contracts.test.EventContract;
import com.sparta.contracts.test.EventExamples;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** process.video into the generated class, and only this video's own raw keys (WRK-01 input validation). */
class JobMessageTest {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final UUID VIDEO = UUID.fromString("0190a8f2-0000-7000-8000-000000000001");

    /** A valid body; checked against events.yaml, so the tests never send what Video can't. */
    static String body(UUID jobId, UUID videoId, int attempt, String thumbnail) {
        String json = """
                {"jobId":"%s","videoId":"%s","attempt":%d,"rawKey":"raw/%s/source.mp4",\
                "thumbnailKey":"raw/%s/thumbnail.%s","requestId":null}"""
                .formatted(jobId, videoId, attempt, videoId, videoId, thumbnail);
        EventContract.assertValid("process.video", json);
        return json;
    }

    static String with(String body, String field, Object value) {
        ObjectNode node = (ObjectNode) JSON.readTree(body);
        node.putPOJO(field, value);
        return JSON.writeValueAsString(node);
    }

    @Test
    void aValidMessageIsReadIntoTheGeneratedClass() throws Exception {
        UUID job = UUID.randomUUID();
        ProcessVideo read = JobMessage.read(body(job, VIDEO, 2, "png"));
        assertThat(read).isEqualTo(new ProcessVideo(job, VIDEO, 2, "raw/" + VIDEO + "/source.mp4",
                "raw/" + VIDEO + "/thumbnail.png", null));
    }

    @Test
    void theContractsExampleIsReadUpToItsKeys() {
        // events.yaml's example has made-up keys: the reading works, the key rule refuses them.
        assertThatThrownBy(() -> JobMessage.read(EventExamples.withUnknownField("process.video")))
                .isInstanceOf(JobMessage.Malformed.class).hasMessageStartingWith("rawKey must be raw/");
    }

    @Test
    void aFieldANewerSenderAddsIsIgnored() throws Exception {
        String newer = with(body(UUID.randomUUID(), VIDEO, 1, "jpg"), EventExamples.UNKNOWN_FIELD, "later");
        assertThat(JobMessage.read(newer).videoId()).isEqualTo(VIDEO);
    }

    @Test
    void onlyThisVideosOwnRawKeysAreAccepted() {
        String valid = body(UUID.randomUUID(), VIDEO, 1, "jpg");
        UUID other = UUID.randomUUID();
        for (String rawKey : new String[] {"raw/" + other + "/source.mp4", "s3://sparta-raw/raw/" + VIDEO
                + "/source.mp4", "raw/" + VIDEO + "/../x/source.mp4", "raw/" + VIDEO + "/source.mov", ""}) {
            assertThatThrownBy(() -> JobMessage.read(with(valid, "rawKey", rawKey))).as(rawKey)
                    .isInstanceOf(JobMessage.Malformed.class).hasMessageContaining("rawKey");
        }
        for (String thumbnail : new String[] {"raw/" + other + "/thumbnail.jpg", "raw/" + VIDEO + "/thumbnail.gif",
                "raw/" + VIDEO + "/source.mp4", "streams/" + VIDEO + "/thumbnail.jpg"}) {
            assertThatThrownBy(() -> JobMessage.read(with(valid, "thumbnailKey", thumbnail))).as(thumbnail)
                    .isInstanceOf(JobMessage.Malformed.class).hasMessageContaining("thumbnailKey");
        }
    }

    @Test
    void anAttemptOutsideOneToThreeIsRefused() {
        String valid = body(UUID.randomUUID(), VIDEO, 1, "jpg");
        for (int attempt : new int[] {0, 4, -1}) {
            assertThatThrownBy(() -> JobMessage.read(with(valid, "attempt", attempt)))
                    .isInstanceOf(JobMessage.Malformed.class).hasMessageContaining("attempt");
        }
        ObjectNode missing = (ObjectNode) JSON.readTree(valid);
        missing.remove("attempt");
        assertThatThrownBy(() -> JobMessage.read(missing.toString())).isInstanceOf(JobMessage.Malformed.class);
    }

    @Test
    void missingIdsAndBrokenBodiesAreMalformed() {
        String valid = body(UUID.randomUUID(), VIDEO, 1, "jpg");
        ObjectNode noJob = (ObjectNode) JSON.readTree(valid);
        noJob.remove("jobId");
        for (String body : new String[] {noJob.toString(), with(valid, "videoId", "not-a-uuid"), "not json", "null",
                "[]", "{}"}) {
            assertThatThrownBy(() -> JobMessage.read(body)).as(body).isInstanceOf(JobMessage.Malformed.class);
        }
    }

    @Test
    void theReasonNeverHoldsTheBody() {
        assertThatThrownBy(() -> JobMessage.read("{\"jobId\":\"secret-looking-value\"}"))
                .isInstanceOf(JobMessage.Malformed.class)
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("secret-looking-value"));
    }
}
