package com.sparta.video.watch;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sparta.contracts.test.EventExamples;
import com.sparta.video.TestAws;

import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

/**
 * Engagement's totals on the whole Video (VID-19: AC-1 to AC-4): engagement.counts on sparta-video--engagement-events
 * as Engagement sends it (EventExamples, the contract's shape), on LocalStack SQS.
 */
class CountsApiTest extends WatchApiSupport {

    static final ObjectMapper JSON = new ObjectMapper();

    SqsClient sqs;
    String queueUrl;

    @BeforeEach
    void open() {
        sqs = TestAws.sqs(aws);
        queueUrl = sqs.getQueueUrl(q -> q.queueName(TestAws.ENGAGEMENT_EVENTS)).queueUrl();
    }

    @AfterEach
    void close() {
        sqs.close();
    }

    void counts(String itemType, UUID item, long likes, long subscribers, long version) throws Exception {
        ObjectNode envelope = (ObjectNode) JSON.readTree(EventExamples.of("engagement.counts"));
        UUID eventId = UUID.randomUUID();
        envelope.put("eventId", eventId.toString()).put("aggregateId", item.toString())
                .put("aggregateVersion", version);
        ((ObjectNode) envelope.get("payload")).put("itemType", itemType).put("itemId", item.toString())
                .put("likes", likes).put("subscribers", subscribers);
        sqs.sendMessage(m -> m.queueUrl(queueUrl).messageBody(envelope.toString()).messageAttributes(Map.of(
                "type", MessageAttributeValue.builder().dataType("String").stringValue("engagement.counts").build(),
                "eventId", MessageAttributeValue.builder().dataType("String").stringValue(eventId.toString()).build(),
                "schemaVersion", MessageAttributeValue.builder().dataType("Number").stringValue("1").build())));
    }

    Map<String, Object> likes(UUID video) {
        return sql.queryForMap("SELECT like_count, likes_version FROM videos WHERE id = ?", video);
    }

    List<Map<String, Object>> copy(UUID vendor) {
        return sql.queryForList("SELECT * FROM vendor_copy WHERE vendor_id = ?", vendor);
    }

    double applied(String table, String group, String result) {
        var counter = meters.find("copy.apply").tags("table", table, "group", group, "result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    /** Nothing waiting or in flight on the queue: every message was handled. */
    boolean drained() {
        return sqs.getQueueAttributes(q -> q.queueUrl(queueUrl).attributeNames(
                QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES,
                QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES_NOT_VISIBLE)).attributes().values().stream()
                .allMatch("0"::equals);
    }

    static void waitFor(BooleanSupplier done) throws InterruptedException {
        long end = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!done.getAsBoolean()) {
            assertThat(System.nanoTime()).as("done within 30 s").isLessThan(end);
            Thread.sleep(100);
        }
    }

    @Test
    void ac1_ac2_theNewestTotalWins() throws Exception {
        UUID video = video(vendor(), "AVAILABLE");
        double stale = applied("videos", "likes", "stale");

        counts("VIDEO", video, 7, 0, 3);
        waitFor(() -> ((Number) likes(video).get("like_count")).longValue() == 7);
        assertThat(likes(video)).containsEntry("likes_version", 4L);

        counts("VIDEO", video, 5, 0, 2);   // late and older
        counts("VIDEO", video, 7, 0, 3);   // the same again
        waitFor(() -> applied("videos", "likes", "stale") >= stale + 2);
        assertThat(likes(video)).containsEntry("like_count", 7L).containsEntry("likes_version", 4L);

        counts("VIDEO", video, 0, 0, 4);   // unliked: a total, so 0 is written
        waitFor(() -> ((Number) likes(video).get("like_count")).longValue() == 0);
    }

    @Test
    void ac3_aChannelNotYetCopied_getsARowWithOnlyItsSubscribers() throws Exception {
        UUID vendor = UUID.randomUUID();

        counts("CHANNEL", vendor, 0, 12, 1);

        waitFor(() -> !copy(vendor).isEmpty());
        Map<String, Object> row = copy(vendor).getFirst();
        assertThat(row).containsEntry("subscribers", 12).containsEntry("subs_version", 2L);
        assertThat(row.get("status")).as("no list shows it until Account's events come").isNull();
        assertThat(row.get("channel_name")).isNull();
    }

    @Test
    void aCopiedChannel_getsItsSubscribers_theRestStays() throws Exception {
        UUID vendor = vendor();   // Kim Films, ACTIVE, 42 subscribers at version 0
        double appliedBefore = applied("vendor_copy", "subscribers", "applied");

        counts("CHANNEL", vendor, 0, 43, 0);   // a counter at version 0 still writes

        waitFor(() -> ((Number) copy(vendor).getFirst().get("subscribers")).intValue() == 43);
        assertThat(copy(vendor).getFirst()).containsEntry("channel_name", "Kim Films")
                .containsEntry("status", "ACTIVE").containsEntry("subs_version", 1L);
        assertThat(applied("vendor_copy", "subscribers", "applied")).isEqualTo(appliedBefore + 1);
    }

    @Test
    void ac4_aDeletedOrUnknownVideo_changesNothing() throws Exception {
        UUID deleted = video(vendor(), "DELETED");
        UUID unknown = UUID.randomUUID();
        UUID deleting = video(vendor(), "DELETING");

        counts("VIDEO", deleted, 9, 0, 5);
        counts("VIDEO", unknown, 9, 0, 5);
        counts("VIDEO", deleting, 9, 0, 5);
        waitFor(() -> ((Number) likes(deleting).get("like_count")).longValue() == 9);   // only DELETED is skipped
        waitFor(this::drained);

        assertThat(likes(deleted)).containsEntry("like_count", 4L).containsEntry("likes_version", 0L);
        assertThat(sql.queryForObject("SELECT count(*) FROM videos WHERE id = ?", Long.class, unknown)).isZero();
    }
}
