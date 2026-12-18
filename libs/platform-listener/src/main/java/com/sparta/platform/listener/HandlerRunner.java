package com.sparta.platform.listener;

import java.time.Duration;
import java.util.UUID;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs one handler for one message, at most once per eventId and consumer (PLT-05 main flow steps 5 to 7, §8.3):
 * <pre>
 * BEGIN
 *   INSERT INTO processed_events ... ON CONFLICT DO NOTHING   (dedupe handlers only)
 *     1 row  → run the handler here
 *     0 rows → a duplicate: skip
 * COMMIT
 * </pre>
 * When the handler throws, everything rolls back (the processed_events row too) and the exception reaches the caller,
 * so the message is not deleted and comes back later. The transaction times out after shared.listener.
 * handler-timeout-sec (45 s, below SQS's 60 s visibility timeout): a slow handler rolls back before SQS gives the
 * message to someone else.
 */
final class HandlerRunner {

    /** What happened to one message. */
    enum Outcome {
        /** The handler ran and its transaction committed. */
        OK,
        /** This consumer already handled the event: nothing ran. */
        DUPLICATE
    }

    private final ProcessedEvents processed;
    private final TransactionTemplate transaction;

    HandlerRunner(PlatformTransactionManager transactions, ProcessedEvents processed, Duration handlerTimeout) {
        if (handlerTimeout.toSeconds() < 1) {
            throw new IllegalArgumentException("the handler timeout must be at least 1 s: " + handlerTimeout);
        }
        this.processed = processed;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setTimeout((int) handlerTimeout.toSeconds());
    }

    /**
     * @param consumer the queue address, e.g. sparta-notification--video-events
     * @param dedupe   false for handlers that are safe to repeat (no processed_events row, AC-9)
     * @param handler  the feature's work; runs inside the transaction and must not open its own
     */
    Outcome run(String consumer, UUID eventId, String eventType, boolean dedupe, Runnable handler) {
        return transaction.execute(status -> {
            if (dedupe && !processed.firstTime(consumer, eventId, eventType)) {
                return Outcome.DUPLICATE;
            }
            handler.run();
            return Outcome.OK;
        });
    }
}
