package com.sparta.video.vendor;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sparta.contracts.test.EventExamples;
import com.sparta.video.TestAccount;
import com.sparta.video.TestAws;

import io.micrometer.core.instrument.MeterRegistry;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;

/**
 * vendor_copy from Account's events (VID-01 AC-1 to AC-4) on a whole Video: real PostgreSQL migrated by Flyway, real
 * SQS on LocalStack (the queue as PLT-12 makes it), the events as Account sends them (EventExamples, the contract's
 * shape). Plus: suspended, reactivated and removed, the signals and their phase, a signal that fails rolls the copy
 * back, and every version is Account's plus 1.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",   // stands in for the migration Job
        "spring.grpc.server.port=0",
        "sparta.aws.account-id=000000000000",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
@Import({TestAccount.class, VendorCopyListenerTest.Recorder.class})
class VendorCopyListenerTest {

    static final ObjectMapper JSON = new ObjectMapper();
    static final String QUEUE = TestAws.ACCOUNT_EVENTS;

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    @Container
    static LocalStackContainer aws = TestAws.create();

    static SqsClient sqs;
    static String queueUrl;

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

    /** The signals as later specs will take them, each in its phase; a vendor in {@link #failFor} fails one. */
    @TestConfiguration(proxyBeanMethods = false)
    static class Recorder {

        static final List<Object> afterCommit = new CopyOnWriteArrayList<>();
        static final List<Object> beforeCommit = new CopyOnWriteArrayList<>();
        static final Set<UUID> failFor = ConcurrentHashMap.newKeySet();

        @TransactionalEventListener
        void renamed(VendorSignals.Renamed signal) {
            afterCommit.add(signal);
        }

        @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
        void suspended(VendorSignals.Suspended signal) {
            if (failFor.contains(signal.vendorId())) {
                throw new IllegalStateException("the cascade failed");
            }
            beforeCommit.add(signal);
        }

        @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
        void removed(VendorSignals.Removed signal) {
            beforeCommit.add(signal);
        }
    }

    @Autowired
    JdbcTemplate sql;

    @Autowired
    MeterRegistry meters;

    @BeforeEach
    void clean() {
        sql.update("DELETE FROM vendor_copy");
        if (queueUrl == null) {
            queueUrl = sqs.getQueueUrl(q -> q.queueName(QUEUE)).queueUrl();
        }
        Recorder.afterCommit.clear();
        Recorder.beforeCommit.clear();
        Recorder.failFor.clear();
    }

    // ── AC-1 ────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void ac1_aVendorsAccountCreatedIsARowWithTheChannelNameAndInvited_atAccountsVersionPlusOne() throws Exception {
        UUID kim = UUID.randomUUID();

        send("account.created", kim, 0, payload -> payload.put("role", "VENDOR").put("vendorName", "Kim Films")
                .putNull("username").putNull("firstName").putNull("lastName"));

        waitFor(() -> row(kim) != null);
        assertThat(row(kim)).containsEntry("channel_name", "Kim Films").containsEntry("status", "INVITED")
                .containsEntry("rights_accepted", false).containsEntry("name_version", 1L)
                .containsEntry("status_version", 1L).containsEntry("rights_version", 0L);
    }

    // ── AC-2 ────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void ac2_renamedVersion5Then4_theNameOf5Stays_andTheSignalIsSentOnce() throws Exception {
        UUID kim = UUID.randomUUID();
        send("account.created", kim, 0, payload -> payload.put("role", "VENDOR").put("vendorName", "Kim Films"));
        waitFor(() -> row(kim) != null);
        double stale = stale("name");

        send("account.renamed", kim, 5, payload -> payload.put("role", "VENDOR").put("vendorName", "Kim Studio"));
        waitFor(() -> "Kim Studio".equals(row(kim).get("channel_name")));
        send("account.renamed", kim, 4, payload -> payload.put("role", "VENDOR").put("vendorName", "Kim Old"));
        waitFor(() -> stale("name") > stale);

        assertThat(row(kim)).containsEntry("channel_name", "Kim Studio").containsEntry("name_version", 6L);
        waitFor(() -> !Recorder.afterCommit.isEmpty());
        assertThat(Recorder.afterCommit).containsExactly(new VendorSignals.Renamed(kim));
    }

    // ── AC-3 ────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void ac3_aCustomersOrTheSuperAdminsEventsWriteNothing() throws Exception {
        UUID mia = UUID.randomUUID();
        UUID admin = UUID.randomUUID();
        UUID kim = UUID.randomUUID();

        send("account.created", mia, 0, payload -> payload.put("role", "CUSTOMER").putNull("vendorName"));
        send("account.renamed", mia, 1, payload -> payload.put("role", "CUSTOMER"));
        send("account.suspended", mia, 2, payload -> payload.put("role", "CUSTOMER"));
        send("account.removed", admin, 3, payload -> payload.put("role", "SUPER_ADMIN"));
        send("account.created", kim, 0, payload -> payload.put("role", "VENDOR").put("vendorName", "Kim Films"));

        waitFor(() -> row(kim) != null);   // the queue is read in order enough: the others were handled too
        Thread.sleep(1000);
        assertThat(sql.queryForObject("SELECT count(*) FROM vendor_copy", Long.class)).isEqualTo(1);
        assertThat(Recorder.beforeCommit).isEmpty();
    }

    // ── AC-4 ────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void ac4_contentRightsAcceptedSetsRightsTrue() throws Exception {
        UUID kim = UUID.randomUUID();
        send("account.created", kim, 0, payload -> payload.put("role", "VENDOR").put("vendorName", "Kim Films"));
        waitFor(() -> row(kim) != null);

        send("account.content_rights_accepted", kim, 2, payload -> { });

        waitFor(() -> Boolean.TRUE.equals(row(kim).get("rights_accepted")));
        assertThat(row(kim)).containsEntry("rights_version", 3L).containsEntry("channel_name", "Kim Films")
                .containsEntry("status", "INVITED");
    }

    // ── the status events and their signals ─────────────────────────────────────────────────────────

    @Test
    void reactivatedIsActive_suspendedIsSuspendedWithItsSignalBeforeTheCommit() throws Exception {
        UUID kim = UUID.randomUUID();
        send("account.created", kim, 0, payload -> payload.put("role", "VENDOR").put("vendorName", "Kim Films"));
        send("account.reactivated", kim, 1, payload -> payload.put("role", "VENDOR"));
        waitFor(() -> row(kim) != null && "ACTIVE".equals(row(kim).get("status")));

        send("account.suspended", kim, 2, payload -> payload.put("role", "VENDOR"));

        waitFor(() -> "SUSPENDED".equals(row(kim).get("status")));
        assertThat(row(kim)).containsEntry("status_version", 3L).containsEntry("channel_name", "Kim Films");
        waitFor(() -> !Recorder.beforeCommit.isEmpty());
        assertThat(Recorder.beforeCommit).containsExactly(new VendorSignals.Suspended(kim));
    }

    @Test
    void removedIsDeleted_theNameStays_andItsSignalIsSent() throws Exception {
        UUID kim = UUID.randomUUID();
        send("account.created", kim, 0, payload -> payload.put("role", "VENDOR").put("vendorName", "Kim Films"));
        waitFor(() -> row(kim) != null);

        send("account.removed", kim, 2, payload -> payload.put("role", "VENDOR"));

        waitFor(() -> "DELETED".equals(row(kim).get("status")));
        assertThat(row(kim)).containsEntry("channel_name", "Kim Films");
        waitFor(() -> !Recorder.beforeCommit.isEmpty());
        assertThat(Recorder.beforeCommit).containsExactly(new VendorSignals.Removed(kim));
    }

    @Test
    void aSignalListenerThatFailsBeforeTheCommitRollsTheCopyBack(CapturedOutput output) throws Exception {
        UUID kim = UUID.randomUUID();
        send("account.created", kim, 0, payload -> payload.put("role", "VENDOR").put("vendorName", "Kim Films"));
        waitFor(() -> row(kim) != null);
        Recorder.failFor.add(kim);

        send("account.suspended", kim, 1, payload -> payload.put("role", "VENDOR"));

        waitFor(() -> output.getAll().contains("listener.failed"));
        assertThat(row(kim)).containsEntry("status", "INVITED").containsEntry("status_version", 1L);
    }

    @Test
    void anUpdateBeforeTheCreateMakesTheRow_andTheLateCreateChangesNothing() throws Exception {
        UUID kim = UUID.randomUUID();
        send("account.renamed", kim, 3, payload -> payload.put("role", "VENDOR").put("vendorName", "Kim Studio"));
        waitFor(() -> row(kim) != null);
        double stale = stale("name");

        send("account.created", kim, 0, payload -> payload.put("role", "VENDOR").put("vendorName", "Kim Films"));

        waitFor(() -> stale("name") > stale);
        assertThat(row(kim)).containsEntry("channel_name", "Kim Studio").containsEntry("name_version", 4L);
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    interface Payload {
        void fill(ObjectNode payload);
    }

    /** Sends one event as Account's outbox relay does: the Envelope JSON with the type and eventId attributes. */
    private static void send(String type, UUID userId, long aggregateVersion, Payload payload) throws Exception {
        ObjectNode envelope = (ObjectNode) JSON.readTree(EventExamples.of(type));
        UUID eventId = UUID.randomUUID();
        envelope.put("eventId", eventId.toString()).put("aggregateId", userId.toString())
                .put("aggregateVersion", aggregateVersion);
        ObjectNode body = (ObjectNode) envelope.get("payload");
        body.put("userId", userId.toString());
        payload.fill(body);
        sqs.sendMessage(m -> m.queueUrl(queueUrl).messageBody(envelope.toString()).messageAttributes(Map.of(
                "type", MessageAttributeValue.builder().dataType("String").stringValue(type).build(),
                "eventId", MessageAttributeValue.builder().dataType("String").stringValue(eventId.toString()).build(),
                "schemaVersion", MessageAttributeValue.builder().dataType("Number").stringValue("1").build())));
    }

    private Map<String, Object> row(UUID vendorId) {
        List<Map<String, Object>> rows = sql.queryForList("SELECT * FROM vendor_copy WHERE vendor_id = ?", vendorId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private double stale(String group) {
        var counter = meters.find("copy.apply").tags("table", "vendor_copy", "group", group, "result", "stale")
                .counter();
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
