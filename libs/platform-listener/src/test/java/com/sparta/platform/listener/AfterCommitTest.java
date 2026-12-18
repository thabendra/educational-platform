package com.sparta.platform.listener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.sparta.platform.listener.HandlerRunner.Outcome;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/** Work outside the database runs only after a real commit (PLT-05 sub-problem 4, AC-6), on a real PostgreSQL. */
@Testcontainers
class AfterCommitTest {

    private static final String CONSUMER = "sparta-notification--video-events";
    private static final String TYPE = "video.published";

    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("notification").withUsername("notification").withPassword("test-only-password");

    static JdbcTemplate jdbc;
    static HandlerRunner runner;

    /** What the "browser" received: the SSE pushes. */
    private final List<String> pushed = new CopyOnWriteArrayList<>();
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(AfterCommit.class);

    @BeforeAll
    static void migrate() {
        Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
                .locations("classpath:db/common", "classpath:db/listener").load().migrate();
        var dataSource = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        runner = new HandlerRunner(new DataSourceTransactionManager(dataSource),
                new ProcessedEvents(new NamedParameterJdbcTemplate(dataSource)), Duration.ofSeconds(45));
        jdbc.execute("CREATE TABLE notice_test (id bigserial PRIMARY KEY, event_id uuid NOT NULL)");
    }

    @BeforeEach
    void setUp() {
        jdbc.execute("TRUNCATE processed_events, notice_test");
        logs.start();
        logger.addAppender(logs);
        logger.setLevel(Level.DEBUG);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
        logger.setLevel(null);
    }

    /** The feature's handler: save the notice, push it after the commit. */
    private Runnable saveAndPush(UUID eventId, String push) {
        return () -> {
            jdbc.update("INSERT INTO notice_test (event_id) VALUES (?)", eventId);
            AfterCommit.run(() -> pushed.add(push));
        };
    }

    @Test
    void theWorkRunsAfterTheCommitInTheOrderRegistered() {
        UUID eventId = UUID.randomUUID();
        var seenInTheDatabase = new CopyOnWriteArrayList<Long>();
        runner.run(CONSUMER, eventId, TYPE, true, () -> {
            jdbc.update("INSERT INTO notice_test (event_id) VALUES (?)", eventId);
            AfterCommit.run(() -> pushed.add("first"));
            AfterCommit.run(() -> {
                pushed.add("second");
                // Runs after the commit: another connection already sees the notice.
                seenInTheDatabase.add(new JdbcTemplate(jdbc.getDataSource())
                        .queryForObject("SELECT count(*) FROM notice_test", Long.class));
            });
            assertThat(pushed).as("nothing runs before the commit").isEmpty();
        });
        assertThat(pushed).containsExactly("first", "second");
        assertThat(seenInTheDatabase).containsExactly(1L);
    }

    @Test
    void whenTheHandlerThrowsTheWorkNeverRuns() {                                           // AC-6
        UUID eventId = UUID.randomUUID();
        assertThatThrownBy(() -> runner.run(CONSUMER, eventId, TYPE, true, () -> {
            saveAndPush(eventId, "new notice!").run();
            throw new IllegalStateException("failed after registering the push");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(pushed).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_test", Long.class)).isZero();
    }

    @Test
    void aDuplicateRunsNothing() {
        UUID eventId = UUID.randomUUID();
        assertThat(runner.run(CONSUMER, eventId, TYPE, true, saveAndPush(eventId, "once"))).isEqualTo(Outcome.OK);
        assertThat(runner.run(CONSUMER, eventId, TYPE, true, saveAndPush(eventId, "twice")))
                .isEqualTo(Outcome.DUPLICATE);
        assertThat(pushed).containsExactly("once");
    }

    @Test
    void aFailingWorkIsLoggedTheOthersStillRunAndTheEventStaysHandled() {
        UUID eventId = UUID.randomUUID();
        Outcome outcome = runner.run(CONSUMER, eventId, TYPE, true, () -> {
            jdbc.update("INSERT INTO notice_test (event_id) VALUES (?)", eventId);
            AfterCommit.run(() -> {
                throw new IllegalStateException("Redis is down");
            });
            AfterCommit.run(() -> pushed.add("still pushed"));
        });

        assertThat(outcome).isEqualTo(Outcome.OK);                       // the message will be deleted
        assertThat(pushed).containsExactly("still pushed");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_events", Long.class)).isEqualTo(1);
        var warning = logs.list.stream().filter(e -> e.getLevel() == Level.WARN).findFirst().orElseThrow();
        assertThat(warning.getMessage()).isEqualTo("listener.after_commit_failed");
        assertThat(String.valueOf(warning.getKeyValuePairs())).contains("IllegalStateException: Redis is down");
    }

    @Test
    void outsideATransactionItIsRefused() {
        assertThatThrownBy(() -> AfterCommit.run(() -> pushed.add("never")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("needs a transaction");
        assertThatThrownBy(() -> AfterCommit.run(null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(pushed).isEmpty();
    }
}
