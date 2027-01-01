package com.sparta.video.watch;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.hamcrest.Matchers.equalTo;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.system.CapturedOutput;

import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.contracts.common.v1.PageRequest;
import com.sparta.contracts.common.v1.VideoCard;
import com.sparta.platform.testing.ErrorSchema;
import com.sparta.contracts.test.EventContract;
import com.sparta.video.home.FeedRedis;

import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.restassured.response.Response;

/**
 * Deleting a video through REST on the whole Video (VID-16 step 1: AC-1's hiding, AC-3, AC-4, AC-7): hidden at once,
 * its job row and video.deleted in one transaction; the files are the job's (step 2).
 */
class DeleteApiTest extends WatchApiSupport {

    ManagedChannel channel;

    @BeforeEach
    void open() {
        holdTheLease(sql);
        channel = InProcessChannelBuilder.forName(SERVER).build();
    }

    /** The test holds the job's lease (PLT-07), so the scheduler can't take the rows these tests look at. */
    static void holdTheLease(org.springframework.jdbc.core.JdbcTemplate sql) {
        sql.update("INSERT INTO job_lock (name, locked_until, locked_by, locked_at) VALUES ('video.delete-jobs',"
                + " now() + interval '1 hour', 'test', now()) ON CONFLICT (name) DO UPDATE SET locked_until ="
                + " EXCLUDED.locked_until, locked_by = EXCLUDED.locked_by, locked_at = EXCLUDED.locked_at");
    }

    @AfterEach
    void close() {
        channel.shutdownNow();
    }

    Response delete(UUID user, String role, Object videoId, String body) {
        return delete(user, role, videoId, body, UUID.randomUUID().toString());
    }

    Response delete(UUID user, String role, Object videoId, String body, String key) {
        var request = given().port(port).contentType("application/json").header("Idempotency-Key", key).body(body);
        if (user != null) {
            request = request.header("X-User-Id", user.toString());
        }
        if (role != null) {
            request = request.header("X-Role", role);
        }
        return request.post("/v1/videos/" + videoId + "/delete");
    }

    static String body(String reason, Boolean reported) {
        StringBuilder json = new StringBuilder("{");
        if (reason != null) {
            json.append("\"reason\":\"").append(reason).append("\"");
        }
        if (reported != null) {
            json.append(reason == null ? "" : ",").append("\"reportToSuperAdmin\":").append(reported);
        }
        return json.append("}").toString();
    }

    static void refusedWith(Response reply, int status, String code) {
        reply.then().statusCode(status).body("error.code", equalTo(code));
        ErrorSchema.assertValid(reply.asString());
    }

    String status(UUID video) {
        return sql.queryForObject("SELECT status FROM videos WHERE id = ?", String.class, video);
    }

    long jobs(UUID video) {
        return sql.queryForObject("SELECT count(*) FROM delete_jobs WHERE video_id = ?", Long.class, video);
    }

    long events(UUID video) {
        return sql.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id = ? AND type = 'video.deleted'",
                Long.class, video);
    }

    /** The video.deleted event as the relay sends it. */
    String event(UUID video) {
        return sql.queryForObject("SELECT json_build_object('eventId', id, 'type', type, 'schemaVersion', schema_version,"
                + " 'occurredAt', to_char(occurred_at AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"'),"
                + " 'aggregateId', aggregate_id, 'aggregateVersion', aggregate_version, 'payload', payload)::text"
                + " FROM outbox WHERE aggregate_id = ? AND type = 'video.deleted'", String.class, video);
    }

    /** One field of the video.deleted payload, as text. */
    String field(UUID video, String name) {
        return sql.queryForObject("SELECT payload ->> ? FROM outbox WHERE aggregate_id = ? AND type = 'video.deleted'",
                String.class, name, video);
    }

    static Status.Code refused(Runnable call) {
        return catchThrowableOfType(StatusRuntimeException.class, call::run).getStatus().getCode();
    }

    @Test
    void ac1_anAvailableVideoDeletedWithAReportedReason_isHiddenAtOnce(CapturedOutput output) {
        UUID vendor = vendor();
        UUID video = video(vendor, "AVAILABLE");
        var customer = as(UUID.randomUUID(), "CUSTOMER", channel);
        customer.listLatest(PageRequest.getDefaultInstance());   // a cached first page
        assertThat(redis.hasKey(FeedRedis.VALUE)).isTrue();

        delete(vendor, "VENDOR", video, body("Outdated: a new series replaces it", true)).then().statusCode(202)
                .body("videoId", equalTo(video.toString())).body("status", equalTo("DELETING"));

        assertThat(status(video)).isEqualTo("DELETING");
        Map<String, Object> row = sql.queryForMap("SELECT deleted_at, delete_reason, delete_reported FROM videos"
                + " WHERE id = ?", video);
        assertThat(row.get("deleted_at")).isNotNull();
        assertThat(row.get("delete_reason")).isEqualTo("Outdated: a new series replaces it");
        assertThat(row.get("delete_reported")).isEqualTo(true);
        assertThat(jobs(video)).isEqualTo(1);
        assertThat(redis.hasKey(FeedRedis.VALUE)).as("the cached first page is dropped").isFalse();

        String event = event(video);
        EventContract.assertValid("video.deleted", event);
        assertThat(field(video, "reported")).isEqualTo("true");
        assertThat(field(video, "vendorId")).isEqualTo(vendor.toString());
        assertThat(field(video, "title")).isEqualTo("Intro");
        assertThat(field(video, "reason")).isEqualTo("Outdated: a new series replaces it");

        assertThat(refused(() -> customer.getWatchVideo(IdRequest.newBuilder().setId(video.toString()).build())))
                .isEqualTo(Status.Code.FAILED_PRECONDITION);
        assertThat(customer.listLatest(PageRequest.getDefaultInstance()).getItemsList()).extracting(VideoCard::getId)
                .doesNotContain(video.toString());
        assertThat(output.getOut()).as("the reason is never logged").doesNotContain("a new series replaces it");
    }

    @Test
    void ac3_anotherVendorsOrAnUnknownVideo_isNotFound() {
        UUID video = video(vendor(), "AVAILABLE");
        UUID other = vendor();
        refusedWith(delete(other, "VENDOR", video, body(null, false)), 404, "NOT_FOUND");
        refusedWith(delete(other, "VENDOR", UUID.randomUUID(), body(null, false)), 404, "NOT_FOUND");
        refusedWith(delete(other, "VENDOR", "nope", body(null, false)), 404, "NOT_FOUND");
        assertThat(status(video)).isEqualTo("AVAILABLE");
        assertThat(jobs(video)).isZero();
        assertThat(events(video)).isZero();
    }

    @Test
    void ac4_aPreparingVideo_isDeleting_asAreRejectedOnes() {
        UUID vendor = vendor();
        UUID preparing = video(vendor, "PREPARING");
        delete(vendor, "VENDOR", preparing, body(null, false)).then().statusCode(202)
                .body("status", equalTo("DELETING"));
        assertThat(status(preparing)).isEqualTo("DELETING");
        assertThat(jobs(preparing)).isEqualTo(1);

        UUID rejected = video(vendor, "REJECTED");
        delete(vendor, "VENDOR", rejected, body(null, false)).then().statusCode(202);
        assertThat(status(rejected)).isEqualTo("DELETING");
    }

    @Test
    void ac7_noReason_isFineUnlessReported() {
        UUID vendor = vendor();
        UUID quiet = video(vendor, "AVAILABLE");
        delete(vendor, "VENDOR", quiet, body(null, false)).then().statusCode(202);
        assertThat(sql.queryForObject("SELECT delete_reason FROM videos WHERE id = ?", String.class, quiet)).isNull();
        EventContract.assertValid("video.deleted", event(quiet));
        assertThat(field(quiet, "reason")).isEmpty();
        assertThat(field(quiet, "reported")).isEqualTo("false");

        UUID reported = video(vendor, "AVAILABLE");
        delete(vendor, "VENDOR", reported, body(null, true)).then().statusCode(400).body("error.field", equalTo("reason"));
        delete(vendor, "VENDOR", reported, body("   ", true)).then().statusCode(400).body("error.field", equalTo("reason"));
        delete(vendor, "VENDOR", reported, body("x".repeat(501), false)).then().statusCode(400)
                .body("error.field", equalTo("reason"));
        delete(vendor, "VENDOR", reported, body("old", null)).then().statusCode(400)
                .body("error.field", equalTo("reportToSuperAdmin"));
        assertThat(status(reported)).isEqualTo("AVAILABLE");
        delete(vendor, "VENDOR", reported, body("x".repeat(500), true)).then().statusCode(202);
    }

    @Test
    void otherStates_areInvalidState() {
        UUID vendor = vendor();
        for (String state : List.of("DELETING", "DELETED", "DELETE_FAILED", "UPLOADING", "UPLOAD_ENDED")) {
            UUID video = video(vendor, state);
            Response reply = delete(vendor, "VENDOR", video, body(null, false));
            assertThat(reply.statusCode()).as(state).isEqualTo(409);
            refusedWith(reply, 409, "INVALID_STATE");
            assertThat(status(video)).isEqualTo(state);
        }
    }

    @Test
    void aDoubleClick_oneDeleteOnly_andTheSameKeyGetsTheSameReply() {
        UUID vendor = vendor();
        UUID video = video(vendor, "AVAILABLE");
        String key = UUID.randomUUID().toString();
        delete(vendor, "VENDOR", video, body(null, false), key).then().statusCode(202);
        delete(vendor, "VENDOR", video, body(null, false), key).then().statusCode(202)
                .body("status", equalTo("DELETING"));
        refusedWith(delete(vendor, "VENDOR", video, body(null, false)), 409, "INVALID_STATE");
        assertThat(jobs(video)).isEqualTo(1);
        assertThat(events(video)).isEqualTo(1);
    }

    @Test
    void onlyAVendor() {
        UUID video = video(vendor(), "AVAILABLE");
        refusedWith(delete(UUID.randomUUID(), "CUSTOMER", video, body(null, false)), 403, "FORBIDDEN");
        refusedWith(delete(UUID.randomUUID(), "SUPER_ADMIN", video, body(null, false)), 403, "FORBIDDEN");
        refusedWith(delete(null, null, video, body(null, false)), 401, "UNAUTHENTICATED");
        assertThat(status(video)).isEqualTo("AVAILABLE");
    }
}
