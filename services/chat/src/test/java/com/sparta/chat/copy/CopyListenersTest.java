package com.sparta.chat.copy;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sparta.contracts.test.EventExamples;
import com.sparta.chat.TestAws;
import com.sparta.chat.TestSync;

import io.micrometer.core.instrument.MeterRegistry;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;

/**
 * user_copy and video_copy from Account's and Video's events (CHT-01 AC-1 to AC-4) on a whole Chat: real PostgreSQL
 * migrated by Flyway, real SQS on LocalStack (the queues as PLT-12 makes them), the events as the owners send them
 * (EventExamples). Plus: suspend, reactivate, remove (the contract's new account.removed on Chat's queue), the groups
 * that keep a late event from undoing another (the details apart from the status), every version the owner's plus 1,
 * and the channel name at Video's own version.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@Import(TestSync.class)
class CopyListenersTest {

    static final ObjectMapper JSON = new ObjectMapper();

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @Container
    static LocalStackContainer aws = TestAws.create();

    static SqsClient sqs;

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        TestAws.settings(registry, aws);
    }

    @BeforeAll
    static void connect() {
        sqs = TestAws.sqs(aws);
    }

    @AfterAll
    static void close() {
        sqs.close();
    }

    @Autowired
    JdbcTemplate sql;

    @Autowired
    MeterRegistry meters;

    @BeforeEach
    void clean() {
        sql.update("DELETE FROM user_copy");
        sql.update("DELETE FROM video_copy");
    }

    // ── user_copy ───────────────────────────────────────────────────────────────────────────────────

    @Test
    void ac1_aCustomersAccountCreated_isAnActiveRowWithTheNames_noEmail() throws Exception {
        UUID mia = UUID.randomUUID();

        account("account.created", mia, 0, p -> p.put("role", "CUSTOMER").put("username", "mia_k")
                .put("firstName", "Mia").put("lastName", "Kern").putNull("vendorName"));

        waitFor(() -> user(mia) != null);
        assertThat(user(mia)).containsEntry("role", "CUSTOMER").containsEntry("username", "mia_k")
                .containsEntry("first_name", "Mia").containsEntry("last_name", "Kern").containsEntry("status", "ACTIVE")
                .containsEntry("version", 1L).containsEntry("status_version", 1L);
        assertThat(sql.queryForObject("SELECT count(*) FROM information_schema.columns WHERE table_name IN"
                + " ('user_copy', 'video_copy') AND column_name LIKE '%email%'", Long.class)).isZero();
    }

    @Test
    void aVendorAndTheSuperAdmin_areCopiedToo_anInvitedVendorIsActive() throws Exception {
        UUID kim = UUID.randomUUID();
        UUID admin = UUID.randomUUID();

        account("account.created", kim, 0, p -> p.put("role", "VENDOR").put("vendorName", "Kim Films")
                .putNull("username").putNull("firstName").putNull("lastName"));
        account("account.created", admin, 0, p -> p.put("role", "SUPER_ADMIN").putNull("vendorName"));

        waitFor(() -> user(kim) != null && user(admin) != null);
        assertThat(user(kim)).containsEntry("role", "VENDOR").containsEntry("status", "ACTIVE")
                .doesNotContainKey("vendor_name");   // a vendor's name lives in video_copy only (§8.10)
        assertThat(user(admin)).containsEntry("role", "SUPER_ADMIN");
    }

    @Test
    void ac2_renamedVersion3ThenALate2_theNamesOf3Stay() throws Exception {
        UUID mia = UUID.randomUUID();
        account("account.created", mia, 0, p -> p.put("role", "CUSTOMER").put("username", "mia_k"));
        waitFor(() -> user(mia) != null);

        account("account.renamed", mia, 3, p -> p.put("role", "CUSTOMER").put("username", "mia_new")
                .put("firstName", "Mia").put("lastName", "New"));
        waitFor(() -> "mia_new".equals(user(mia).get("username")));
        double stale = stale("user_copy", "profile");
        account("account.renamed", mia, 2, p -> p.put("role", "CUSTOMER").put("username", "mia_old")
                .put("firstName", "Mia").put("lastName", "Old"));
        waitFor(() -> stale("user_copy", "profile") > stale);

        assertThat(user(mia)).containsEntry("username", "mia_new").containsEntry("last_name", "New")
                .containsEntry("version", 4L);
    }

    @Test
    void aLateSuspension_isNotUndoneByANewerRename_theirOwnGroups() throws Exception {
        UUID mia = UUID.randomUUID();
        account("account.renamed", mia, 5, p -> p.put("role", "CUSTOMER").put("username", "mia_new"));
        waitFor(() -> user(mia) != null);

        account("account.suspended", mia, 4, p -> p.put("role", "CUSTOMER"));

        waitFor(() -> "SUSPENDED".equals(user(mia).get("status")));
        assertThat(user(mia)).containsEntry("username", "mia_new").containsEntry("version", 6L)
                .containsEntry("status_version", 5L);
    }

    @Test
    void suspendedReactivatedRemoved_theRowStaysDeleted_andALateEventChangesNothing() throws Exception {
        UUID mia = UUID.randomUUID();
        account("account.created", mia, 0, p -> p.put("role", "CUSTOMER").put("username", "mia_k"));
        account("account.suspended", mia, 1, p -> p.put("role", "CUSTOMER"));
        waitFor(() -> user(mia) != null && "SUSPENDED".equals(user(mia).get("status")));
        account("account.reactivated", mia, 2, p -> p.put("role", "CUSTOMER"));
        waitFor(() -> "ACTIVE".equals(user(mia).get("status")));

        account("account.removed", mia, 3, p -> p.put("role", "CUSTOMER"));
        waitFor(() -> "DELETED".equals(user(mia).get("status")));
        double stale = stale("user_copy", "status");
        account("account.reactivated", mia, 2, p -> p.put("role", "CUSTOMER"));
        waitFor(() -> stale("user_copy", "status") > stale);

        assertThat(user(mia)).containsEntry("status", "DELETED").containsEntry("status_version", 4L)
                .containsEntry("username", "mia_k");
    }

    // ── video_copy ──────────────────────────────────────────────────────────────────────────────────

    @Test
    void ac3_aVendorRename_changesEveryOneOfTheirVideos_andALateOlderRenameNothing() throws Exception {
        UUID kim = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        account("account.created", kim, 0, p -> p.put("role", "VENDOR").put("vendorName", "Kim Films"));
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        UUID othersVideo = UUID.randomUUID();
        published(first, kim, "Intro", 2, "Kim Films", 1);
        published(second, kim, "Part 2", 2, "Kim Films", 1);
        published(othersVideo, other, "Elsewhere", 2, "Other Co", 1);
        waitFor(() -> user(kim) != null && video(first) != null && video(second) != null && video(othersVideo) != null);

        account("account.renamed", kim, 4, p -> p.put("role", "VENDOR").put("vendorName", "Kim Studio")
                .putNull("username").putNull("firstName").putNull("lastName"));

        waitFor(() -> "Kim Studio".equals(video(second).get("channel_name")));
        for (UUID video : List.of(first, second)) {
            assertThat(video(video)).containsEntry("channel_name", "Kim Studio")
                    .containsEntry("channel_name_version", 5L).containsEntry("title", video.equals(first)
                            ? "Intro" : "Part 2");
        }
        assertThat(video(othersVideo)).containsEntry("channel_name", "Other Co");

        double stale = stale("video_copy", "channel");
        account("account.renamed", kim, 3, p -> p.put("role", "VENDOR").put("vendorName", "Kim Old"));
        waitFor(() -> stale("video_copy", "channel") > stale);
        assertThat(video(first)).containsEntry("channel_name", "Kim Studio");
    }

    @Test
    void aRenameReachingChatBeforeAnOlderPublish_keepsTheNewName() throws Exception {
        UUID kim = UUID.randomUUID();
        UUID video = UUID.randomUUID();
        published(video, kim, "Intro", 2, "Kim Films", 1);
        waitFor(() -> video(video) != null);
        account("account.renamed", kim, 4, p -> p.put("role", "VENDOR").put("vendorName", "Kim Studio"));
        waitFor(() -> "Kim Studio".equals(video(video).get("channel_name")));
        double stale = stale("video_copy", "channel");

        published(video, kim, "Intro", 2, "Kim Films", 1);   // redelivered, with the old name and version

        waitFor(() -> stale("video_copy", "channel") > stale);
        assertThat(video(video)).containsEntry("channel_name", "Kim Studio").containsEntry("channel_name_version", 5L);
    }

    @Test
    void ac1_published_isAvailableWithTitleThumbVendorAndChannel_thenDeleted_andALatePublishChangesNothing()
            throws Exception {
        UUID kim = UUID.randomUUID();
        UUID video = UUID.randomUUID();
        published(video, kim, "Intro", 3, "Kim Films", 2);
        waitFor(() -> video(video) != null);
        assertThat(video(video)).containsEntry("status", "AVAILABLE").containsEntry("vendor_id", kim)
                .containsEntry("title", "Intro").containsEntry("thumb_key", "thumbnails/" + video + "/1.jpg")
                .containsEntry("version", 4L).containsEntry("details_version", 4L)
                .containsEntry("channel_name", "Kim Films").containsEntry("channel_name_version", 2L);

        videoEvent("video.deleted", video, 6, p -> p.put("vendorId", kim.toString()));
        waitFor(() -> "DELETED".equals(video(video).get("status")));
        double stale = stale("video_copy", "video");
        published(video, kim, "Intro", 3, "Kim Films", 2);
        waitFor(() -> stale("video_copy", "video") > stale);

        assertThat(video(video)).containsEntry("status", "DELETED").containsEntry("version", 7L)
                .containsEntry("title", "Intro");
    }

    @Test
    void aDeleteForAVideoNeverPublished_makesADeletedRow() throws Exception {
        UUID video = UUID.randomUUID();

        videoEvent("video.deleted", video, 2, p -> p.put("vendorId", UUID.randomUUID().toString()));

        waitFor(() -> video(video) != null);
        assertThat(video(video)).containsEntry("status", "DELETED").containsEntry("version", 3L);
    }

    @Test
    void aChannelNameVersion0_setsNoName_andThePublishStillCounts() throws Exception {
        UUID video = UUID.randomUUID();

        published(video, UUID.randomUUID(), "Intro", 1, null, 0);

        waitFor(() -> video(video) != null);
        assertThat(video(video)).containsEntry("status", "AVAILABLE").containsEntry("channel_name", null)
                .containsEntry("channel_name_version", 0L);
    }

    @Test
    void ac2_deletedThenALateUpdated_isStillDeleted() throws Exception {
        UUID video = UUID.randomUUID();
        published(video, UUID.randomUUID(), "Intro", 2, "Kim Films", 1);
        videoEvent("video.deleted", video, 6, p -> p.put("vendorId", UUID.randomUUID().toString()));
        waitFor(() -> video(video) != null && "DELETED".equals(video(video).get("status")));

        videoEvent("video.updated", video, 4, p -> p.put("title", "Intro, late").put("thumbKey", "thumbnails/x/4.jpg"));

        waitFor(() -> "Intro, late".equals(video(video).get("title")));   // the details are their own group
        assertThat(video(video)).containsEntry("status", "DELETED").containsEntry("version", 7L);
    }

    @Test
    void videoUpdated_changesTitleAndThumbnail_andOneBeforeItsPublishIsKept() throws Exception {
        UUID kim = UUID.randomUUID();
        UUID video = UUID.randomUUID();
        UUID early = UUID.randomUUID();
        published(video, kim, "Intro", 2, "Kim Films", 1);
        waitFor(() -> video(video) != null);

        videoEvent("video.updated", video, 5, p -> p.put("title", "Intro, revised").put("thumbKey", "thumbnails/v/5.jpg"));
        videoEvent("video.updated", early, 5, p -> p.put("title", "Newer title").put("thumbKey", "thumbnails/e/5.jpg"));

        waitFor(() -> "Intro, revised".equals(video(video).get("title")) && video(early) != null);
        assertThat(video(video)).containsEntry("thumb_key", "thumbnails/v/5.jpg").containsEntry("status", "AVAILABLE")
                .containsEntry("version", 3L).containsEntry("details_version", 6L);
        assertThat(video(early)).as("not Available before its publish").containsEntry("status", null);

        published(early, kim, "Old title", 2, "Kim Films", 1);   // the publish arrives after its update

        waitFor(() -> "AVAILABLE".equals(video(early).get("status")));
        assertThat(video(early)).containsEntry("title", "Newer title").containsEntry("thumb_key", "thumbnails/e/5.jpg");
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    interface Payload {
        void fill(ObjectNode payload);
    }

    private void account(String type, UUID userId, long version, Payload payload) throws Exception {
        send(TestAws.ACCOUNT_EVENTS, type, userId, version, body -> {
            body.put("userId", userId.toString());
            payload.fill(body);
        });
    }

    private void videoEvent(String type, UUID videoId, long version, Payload payload) throws Exception {
        send(TestAws.VIDEO_EVENTS, type, videoId, version, body -> {
            body.put("videoId", videoId.toString());
            payload.fill(body);
        });
    }

    private void published(UUID video, UUID vendor, String title, long version, String channelName,
            long channelNameVersion) throws Exception {
        videoEvent("video.published", video, version, p -> {
            p.put("vendorId", vendor.toString()).put("title", title).put("channelNameVersion", channelNameVersion)
                    .put("thumbKey", "thumbnails/" + video + "/1.jpg");
            if (channelName == null) {
                p.putNull("channelName");
            } else {
                p.put("channelName", channelName);
            }
        });
    }

    /** Sends one event as the owner's outbox relay does: the Envelope JSON with the type and eventId attributes. */
    private static void send(String queue, String type, UUID aggregateId, long aggregateVersion, Payload payload)
            throws Exception {
        ObjectNode envelope = (ObjectNode) JSON.readTree(EventExamples.of(type));
        UUID eventId = UUID.randomUUID();
        envelope.put("eventId", eventId.toString()).put("aggregateId", aggregateId.toString())
                .put("aggregateVersion", aggregateVersion);
        payload.fill((ObjectNode) envelope.get("payload"));
        String url = sqs.getQueueUrl(q -> q.queueName(queue)).queueUrl();
        sqs.sendMessage(m -> m.queueUrl(url).messageBody(envelope.toString()).messageAttributes(Map.of(
                "type", MessageAttributeValue.builder().dataType("String").stringValue(type).build(),
                "eventId", MessageAttributeValue.builder().dataType("String").stringValue(eventId.toString()).build(),
                "schemaVersion", MessageAttributeValue.builder().dataType("Number").stringValue("1").build())));
    }

    private Map<String, Object> user(UUID id) {
        List<Map<String, Object>> rows = sql.queryForList("SELECT * FROM user_copy WHERE user_id = ?", id);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private Map<String, Object> video(UUID id) {
        List<Map<String, Object>> rows = sql.queryForList("SELECT * FROM video_copy WHERE video_id = ?", id);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private double stale(String table, String group) {
        var counter = meters.find("copy.apply").tags("table", table, "group", group, "result", "stale").counter();
        return counter == null ? 0 : counter.count();
    }

    private static void waitFor(BooleanSupplier done) throws InterruptedException {
        long end = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!done.getAsBoolean()) {
            assertThat(System.nanoTime()).as("done within 20 s").isLessThan(end);
            Thread.sleep(100);
        }
    }
}
