package com.sparta.video.watch;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sparta.contracts.common.v1.PageRequest;
import com.sparta.contracts.test.EventContract;
import com.sparta.contracts.test.EventExamples;
import com.sparta.video.TestAws;
import com.sparta.video.delete.DeleteJob;
import com.sparta.video.home.FeedRedis;
import com.sparta.video.processing.MediaFiles;
import com.sparta.video.upload.RawStorage;

import io.grpc.ManagedChannel;
import io.grpc.inprocess.InProcessChannelBuilder;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

/**
 * A removed vendor's videos on the whole Video (VID-18: AC-1 to AC-4): account.removed on the account events queue as
 * Account sends it, then VID-16's job on LocalStack S3. The test holds the job's lease, so the scheduler leaves the
 * rows to the runs called here.
 */
class RemovedVendorTest extends WatchApiSupport {

    static final ObjectMapper JSON = new ObjectMapper();
    static final List<String> HIDDEN = List.of("AVAILABLE", "PREPARING", "REJECTED", "DELETE_FAILED");
    static final List<String> LEFT = List.of("DELETING", "DELETED", "UPLOADING", "UPLOAD_ENDED");

    @Autowired
    DeleteJob job;

    SqsClient sqs;
    S3Client s3;
    String queueUrl;
    ManagedChannel channel;

    @BeforeEach
    void open() {
        DeleteApiTest.holdTheLease(sql);
        sql.update("DELETE FROM delete_jobs");   // other tests' rows: the runs here do this test's rows
        sqs = TestAws.sqs(aws);
        s3 = TestAws.s3(aws);
        queueUrl = sqs.getQueueUrl(q -> q.queueName(TestAws.ACCOUNT_EVENTS)).queueUrl();
        channel = InProcessChannelBuilder.forName(SERVER).build();
    }

    @AfterEach
    void close() {
        sqs.close();
        s3.close();
        channel.shutdownNow();
    }

    /** account.removed as Account's outbox relay sends it; the copy's status_version is 1, so version 2 applies. */
    void removed(UUID vendor, UUID eventId) throws Exception {
        ObjectNode envelope = (ObjectNode) JSON.readTree(EventExamples.of("account.removed"));
        envelope.put("eventId", eventId.toString()).put("aggregateId", vendor.toString()).put("aggregateVersion", 2);
        ((ObjectNode) envelope.get("payload")).put("userId", vendor.toString()).put("role", "VENDOR");
        sqs.sendMessage(m -> m.queueUrl(queueUrl).messageBody(envelope.toString()).messageAttributes(Map.of(
                "type", MessageAttributeValue.builder().dataType("String").stringValue("account.removed").build(),
                "eventId", MessageAttributeValue.builder().dataType("String").stringValue(eventId.toString()).build(),
                "schemaVersion", MessageAttributeValue.builder().dataType("Number").stringValue("1").build())));
    }

    /** The vendor's videos: 50 in each status that is hidden, one in each that is left. */
    List<UUID> videos(UUID vendor) {
        List<UUID> hidden = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            hidden.add(video(vendor, HIDDEN.get(i % HIDDEN.size())));
        }
        return hidden;
    }

    long count(String sqlText, Object... args) {
        return sql.queryForObject(sqlText, Long.class, args);
    }

    long statuses(UUID vendor, String status) {
        return count("SELECT count(*) FROM videos WHERE vendor_id = ? AND status = ?", vendor, status);
    }

    long jobs(UUID vendor) {
        return count("SELECT count(*) FROM delete_jobs j JOIN videos v ON v.id = j.video_id WHERE v.vendor_id = ?",
                vendor);
    }

    long events(UUID vendor) {
        return count("SELECT count(*) FROM outbox WHERE type = 'video.deleted' AND payload ->> 'vendorId' = ?",
                vendor.toString());
    }

    double removedCount() {
        var counter = meters.find("video.vendor.removed.videos").counter();
        return counter == null ? 0 : counter.count();
    }

    void put(String bucket, String key) {
        s3.putObject(r -> r.bucket(bucket).key(key), RequestBody.fromBytes(new byte[2]));
    }

    List<String> keys(String bucket, String prefix) {
        return s3.listObjectsV2Paginator(r -> r.bucket(bucket).prefix(prefix)).contents().stream()
                .map(o -> o.key()).toList();
    }

    /** Nothing waiting or in flight on the account events queue: every message was handled. */
    boolean queueDrained() {
        Map<QueueAttributeName, String> attributes = sqs.getQueueAttributes(q -> q.queueUrl(queueUrl).attributeNames(
                QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES,
                QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES_NOT_VISIBLE)).attributes();
        return attributes.values().stream().allMatch("0"::equals);
    }

    static void waitFor(BooleanSupplier done) throws InterruptedException {
        long end = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!done.getAsBoolean()) {
            assertThat(System.nanoTime()).as("done within 30 s").isLessThan(end);
            Thread.sleep(100);
        }
    }

    @Test
    void ac1_twoHundredVideosInMixedStates_allHiddenAtOnce(CapturedOutput output) throws Exception {
        UUID vendor = vendor();
        List<UUID> hidden = videos(vendor);
        List<UUID> left = LEFT.stream().map(status -> video(vendor, status)).toList();
        UUID other = video(vendor(), "AVAILABLE");
        as(UUID.randomUUID(), "CUSTOMER", channel).listLatest(PageRequest.getDefaultInstance());   // a cached page
        assertThat(redis.hasKey(FeedRedis.VALUE)).isTrue();
        double before = removedCount();

        removed(vendor, UUID.randomUUID());

        waitFor(() -> statuses(vendor, "DELETING") == 201);   // the 200, and the one already DELETING
        for (String status : HIDDEN) {
            assertThat(statuses(vendor, status)).as(status).isZero();
        }
        assertThat(jobs(vendor)).isEqualTo(200);
        assertThat(events(vendor)).isEqualTo(200);
        assertThat(count("SELECT count(*) FROM videos WHERE vendor_id = ? AND status = 'DELETING'"
                + " AND delete_reason = 'Channel removed' AND NOT delete_reported AND deleted_at IS NOT NULL",
                vendor)).isEqualTo(200);
        for (int i = 0; i < left.size(); i++) {
            assertThat(sql.queryForObject("SELECT status FROM videos WHERE id = ?", String.class, left.get(i)))
                    .isEqualTo(LEFT.get(i));
        }
        assertThat(sql.queryForObject("SELECT status FROM videos WHERE id = ?", String.class, other))
                .as("another vendor's video").isEqualTo("AVAILABLE");

        UUID one = hidden.getFirst();
        String event = sql.queryForObject("SELECT json_build_object('eventId', id, 'type', type, 'schemaVersion',"
                + " schema_version, 'occurredAt', to_char(occurred_at AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"'),"
                + " 'aggregateId', aggregate_id, 'aggregateVersion', aggregate_version, 'payload', payload)::text"
                + " FROM outbox WHERE aggregate_id = ? AND type = 'video.deleted'", String.class, one);
        EventContract.assertValid("video.deleted", event);
        assertThat(sql.queryForObject("SELECT payload ->> 'reason' FROM outbox WHERE aggregate_id = ?"
                + " AND type = 'video.deleted'", String.class, one)).isEqualTo("Channel removed");
        assertThat(sql.queryForObject("SELECT payload ->> 'reported' FROM outbox WHERE aggregate_id = ?"
                + " AND type = 'video.deleted'", String.class, one)).isEqualTo("false");

        waitFor(() -> !redis.hasKey(FeedRedis.VALUE));
        assertThat(removedCount()).isEqualTo(before + 200);
        waitFor(() -> output.getOut().contains("vendor.videos_removed"));
    }

    @Test
    void ac2_ac3_theJobsDeleteEverything_aPreparingVideosRawFileFirst() throws Exception {
        UUID vendor = vendor();
        UUID preparing = video(vendor, "PREPARING");
        UUID available = video(vendor, "AVAILABLE");
        List<UUID> rest = new ArrayList<>();
        for (int i = 0; i < 28; i++) {
            rest.add(video(vendor, HIDDEN.get(i % HIDDEN.size())));
        }
        put(TestAws.RAW_BUCKET, RawStorage.sourceKey(preparing));
        put(TestAws.RAW_BUCKET, RawStorage.sourceKey(available));
        put(TestAws.MEDIA_BUCKET, MediaFiles.streamsPrefix(available) + "720p/seg0.ts");
        put(TestAws.MEDIA_BUCKET, MediaFiles.thumbnailsPrefix(available) + "1.jpg");

        removed(vendor, UUID.randomUUID());
        waitFor(() -> jobs(vendor) == 30);
        assertThat(sql.queryForObject("SELECT status FROM videos WHERE id = ?", String.class, preparing))
                .isEqualTo("DELETING");

        for (int run = 0; run < 10 && jobs(vendor) > 0; run++) {   // 10 rows a run, as every 10 s
            job.run(DeleteJobTest.RUN);
        }

        assertThat(jobs(vendor)).isZero();
        assertThat(statuses(vendor, "DELETED")).isEqualTo(30);
        assertThat(keys(TestAws.RAW_BUCKET, "raw/" + preparing + "/")).as("the Worker stops").isEmpty();
        assertThat(keys(TestAws.RAW_BUCKET, "raw/" + available + "/")).isEmpty();
        assertThat(keys(TestAws.MEDIA_BUCKET, MediaFiles.streamsPrefix(available))).isEmpty();
        assertThat(keys(TestAws.MEDIA_BUCKET, MediaFiles.thumbnailsPrefix(available))).isEmpty();
    }

    @Test
    void ac4_deliveredTwice_noExtraRows() throws Exception {
        UUID vendor = vendor();
        for (String status : HIDDEN) {
            video(vendor, status);
        }
        UUID eventId = UUID.randomUUID();

        removed(vendor, eventId);
        waitFor(() -> jobs(vendor) == 4);
        removed(vendor, eventId);      // the same message again
        removed(vendor, UUID.randomUUID());   // and a second delivery with its own id
        waitFor(this::queueDrained);

        assertThat(jobs(vendor)).isEqualTo(4);
        assertThat(events(vendor)).isEqualTo(4);
        assertThat(statuses(vendor, "DELETING")).isEqualTo(4);
    }
}
