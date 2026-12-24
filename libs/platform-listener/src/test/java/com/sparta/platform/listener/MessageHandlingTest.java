package com.sparta.platform.listener;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import com.sparta.contracts.events.AccountCreated;
import com.sparta.contracts.events.AccountRenamed;
import com.sparta.contracts.events.Envelope;
import com.sparta.contracts.events.EventTypes;
import com.sparta.contracts.test.EventExamples;
import com.sparta.platform.listener.MessageHandling.Decision;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Delete or keep, and what is logged (PLT-05 sub-problem 3: the "receive-count to DLQ logging" unit test). No
 * database: these handlers have dedupe = false, and the transaction manager does nothing.
 */
class MessageHandlingTest {

    private static final String QUEUE = "sparta-chat--account-events";         // maxReceiveCount 5 in events.yaml
    private static final String SECRET = "a-private-detail-of-the-payload";

    /** A transaction manager without a database: begin, commit and rollback do nothing. */
    static final class NoDatabase extends AbstractPlatformTransactionManager {
        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }
    }

    static class Handlers {
        @SpartaListener(queue = QUEUE, type = EventTypes.Names.ACCOUNT_CREATED, dedupe = false)
        void onCreated(Envelope<AccountCreated> event) {
        }

        @SpartaListener(queue = QUEUE, type = EventTypes.Names.ACCOUNT_RENAMED, dedupe = false)
        void onRenamed(Envelope<AccountRenamed> event) {
            throw new IllegalStateException("the copy table is locked");
        }
    }

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(MessageHandling.class);
    private MessageHandling handling;

    @BeforeEach
    void setUp() {
        logs.start();
        logger.addAppender(logs);
        logger.setLevel(Level.DEBUG);
        var registry = new ListenerRegistry();
        registry.register(new Handlers());
        var runner = new HandlerRunner(new NoDatabase(), null, Duration.ofSeconds(45));
        var dispatcher = new ListenerDispatcher(registry, runner, JsonMapper.builder().build());
        handling = new MessageHandling(dispatcher, QueueContract.load(),
                new ListenerMetrics(new io.micrometer.core.instrument.simple.SimpleMeterRegistry()));
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
        logger.setLevel(null);
    }

    private static Map<String, String> attributes(String type, UUID eventId) {
        return Map.of("type", type, "schemaVersion", "1", "eventId", eventId.toString());
    }

    /** The example of {@code type}, with SECRET in its payload (in username, where the type has one). */
    private static String envelope(UUID eventId, String type) {
        return ListenerDispatcherTest.example(EventExamples.of(type), eventId, message -> {
            ObjectNode payload = (ObjectNode) message.get("payload");
            payload.put(payload.has("username") ? "username" : "note", SECRET);
        });
    }

    private Decision handle(String type, int receiveCount) {
        UUID eventId = UUID.randomUUID();
        return handling.handle(QUEUE, attributes(type, eventId), envelope(eventId, type), receiveCount);
    }

    private List<String> events(Level level) {
        return logs.list.stream().filter(e -> e.getLevel() == level).map(ILoggingEvent::getMessage).toList();
    }

    private Map<String, Object> fields(String message) {
        var event = logs.list.stream().filter(e -> e.getMessage().startsWith(message)).findFirst().orElseThrow();
        return event.getKeyValuePairs().stream().collect(java.util.stream.Collectors.toMap(kv -> kv.key,
                kv -> kv.value));
    }

    @Test
    void aHandledMessageIsDeletedWithoutAWarning() {
        assertThat(handle("account.created", 1)).isEqualTo(Decision.DELETE);
        assertThat(events(Level.WARN)).isEmpty();
        assertThat(events(Level.ERROR)).isEmpty();
    }

    @Test
    void aFailedTryKeepsTheMessageAndWarnsWithTheTryNumber() {                              // AC-3
        assertThat(handle("account.renamed", 2)).isEqualTo(Decision.KEEP);
        assertThat(events(Level.WARN)).containsExactly("listener.failed");
        assertThat(events(Level.ERROR)).isEmpty();
        assertThat(fields("listener.failed")).containsEntry("queue", QUEUE).containsEntry("type", "account.renamed")
                .containsEntry("receiveCount", 2)
                .containsEntry("error", "IllegalStateException: the copy table is locked");
    }

    @Test
    void theLastTrySaysTheMessageMovesToTheDlq() {                                          // AC-4
        assertThat(handle("account.renamed", 5)).isEqualTo(Decision.KEEP);
        assertThat(events(Level.WARN)).containsExactly("listener.failed");
        assertThat(events(Level.ERROR)).containsExactly("listener.to_dlq: moving to the DLQ after this try");
        assertThat(fields("listener.to_dlq")).containsEntry("receiveCount", 5).containsEntry("type", "account.renamed");
    }

    @Test
    void aTypeWithoutAHandlerIsDeletedWithAWarning() {                                      // AC-7
        assertThat(handle("account.suspended", 1)).isEqualTo(Decision.DELETE);
        assertThat(events(Level.WARN)).containsExactly("listener.no_handler");
        assertThat(fields("listener.no_handler")).containsEntry("type", "account.suspended");
    }

    @Test
    void aBrokenMessageIsKeptForTheDlqWithAnError() {
        UUID eventId = UUID.randomUUID();
        assertThat(handling.handle(QUEUE, attributes("account.created", eventId), "{not json " + SECRET, 1))
                .isEqualTo(Decision.KEEP);
        assertThat(events(Level.ERROR)).containsExactly("listener.broken");

        assertThat(handling.handle(QUEUE, attributes("account.created", eventId), "{not json", 5))
                .isEqualTo(Decision.KEEP);
        assertThat(events(Level.ERROR)).containsExactly("listener.broken", "listener.broken",
                "listener.to_dlq: moving to the DLQ after this try");
    }

    @Test
    void theLogsNeverShowTheBody() {
        handle("account.created", 1);
        handle("account.renamed", 5);
        handle("account.suspended", 1);
        handling.handle(QUEUE, attributes("account.created", UUID.randomUUID()), "{\"x\":\"" + SECRET, 1);
        assertThat(logs.list).isNotEmpty();
        assertThat(logs.list).allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).doesNotContain(SECRET);
            assertThat(String.valueOf(event.getKeyValuePairs())).doesNotContain(SECRET);
        });
    }

    @Test
    void aDatabaseThatCanNotBeReachedIsToldApartFromAHandlerBug() {
        assertThat(MessageHandling.databaseDown(new org.springframework.transaction.CannotCreateTransactionException(
                "no connection"))).isTrue();
        assertThat(MessageHandling.databaseDown(new IllegalStateException("wrapped",
                new java.sql.SQLTransientConnectionException("timeout")))).isTrue();
        assertThat(MessageHandling.databaseDown(new IllegalStateException("a bug"))).isFalse();
    }

    @Test
    void anErrorTextIsCutTo500Characters() {
        assertThat(MessageHandling.error(new IllegalStateException("e".repeat(2_000)))).hasSize(500);
    }
}
