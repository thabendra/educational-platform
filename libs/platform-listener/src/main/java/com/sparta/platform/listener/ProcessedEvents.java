package com.sparta.platform.listener;

import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.sparta.platform.core.sql.SqlFiles;

/**
 * The processed_events table of a listening service (PLT-05, §8.3): which events each consumer has already handled.
 * The SQL is in {@code sql/listener/mark_processed.sql}.
 */
final class ProcessedEvents {

    static final int MAX_CONSUMER = 80;
    static final int MAX_TYPE = 64;

    private final NamedParameterJdbcTemplate jdbc;
    private final SqlFiles sql;

    ProcessedEvents(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.sql = SqlFiles.load(ProcessedEvents.class, "sql/listener", "mark_processed");
    }

    /**
     * Marks the event as handled by {@code consumer}, inside the caller's transaction, so the mark is kept only if the
     * handler's work is.
     *
     * @return true the first time (run the handler); false when this consumer already handled it (skip)
     */
    boolean firstTime(String consumer, UUID eventId, String eventType) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException(
                    "processed_events is written in the handler's transaction, never on its own");
        }
        if (consumer == null || consumer.isBlank() || consumer.length() > MAX_CONSUMER) {
            throw new IllegalArgumentException("consumer must be 1 to " + MAX_CONSUMER + " characters: " + consumer);
        }
        if (eventId == null) {
            throw new IllegalArgumentException("eventId is required");
        }
        if (eventType == null || eventType.isBlank() || eventType.length() > MAX_TYPE) {
            throw new IllegalArgumentException("event type must be 1 to " + MAX_TYPE + " characters: " + eventType);
        }
        return jdbc.update(sql.get("mark_processed"), new MapSqlParameterSource()
                .addValue("consumer", consumer)
                .addValue("eventId", eventId)
                .addValue("eventType", eventType)) == 1;
    }
}
