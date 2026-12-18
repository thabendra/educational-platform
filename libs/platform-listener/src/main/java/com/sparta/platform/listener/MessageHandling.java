package com.sparta.platform.listener;

import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Handles one received message and decides whether it is deleted from the queue (PLT-05 main flow step 7 and the
 * "Handler throws" flow):
 * <ul>
 *   <li>handled or a duplicate: DELETE;</li>
 *   <li>no handler for its type in this service: DELETE and WARN {@code listener.no_handler} (it can never be handled
 *       here);</li>
 *   <li>the handler threw: KEEP and WARN {@code listener.failed}. SQS gives it again after the visibility timeout;
 *       on its last try (the queue's maxReceiveCount) also ERROR {@code listener.to_dlq}, then SQS moves it to the
 *       DLQ by itself;</li>
 *   <li>a message that can't be read: KEEP and ERROR {@code listener.broken}, so it ends in the DLQ for a person.</li>
 * </ul>
 * Nothing else is ever deleted unprocessed. Logs name the problem, never the body.
 */
final class MessageHandling {

    /** What to do with the SQS message. */
    enum Decision {
        DELETE,
        KEEP,
        /** Kept because the database can't be reached: the poller counts these and pauses (S3). */
        KEEP_DATABASE_DOWN
    }

    static final int MAX_ERROR = 500;

    private static final Logger log = LoggerFactory.getLogger(MessageHandling.class);

    private final ListenerDispatcher dispatcher;
    private final QueueContract contract;
    private final ListenerMetrics metrics;

    MessageHandling(ListenerDispatcher dispatcher, QueueContract contract, ListenerMetrics metrics) {
        this.dispatcher = dispatcher;
        this.contract = contract;
        this.metrics = metrics;
    }

    /** @param receiveCount SQS's ApproximateReceiveCount of this message: 1 on its first try */
    Decision handle(String queue, Map<String, String> attributes, String body, int receiveCount) {
        String type = attributes.get("type");
        String eventId = attributes.get("eventId");
        long start = System.nanoTime();
        ListenerMetrics.Result counted = ListenerMetrics.Result.FAILED;
        try {
            ListenerDispatcher.Result result = dispatcher.dispatch(queue, attributes, body);
            switch (result) {
                case DUPLICATE -> {
                    counted = ListenerMetrics.Result.DUPLICATE;
                    log.atDebug().addKeyValue("event", "listener.duplicate").addKeyValue("queue", queue)
                            .addKeyValue("type", type).addKeyValue("eventId", eventId).log("listener.duplicate");
                }
                case NO_HANDLER -> {
                    counted = ListenerMetrics.Result.NO_HANDLER;
                    log.atWarn().addKeyValue("event", "listener.no_handler").addKeyValue("queue", queue)
                            .addKeyValue("type", type).addKeyValue("eventId", eventId).log("listener.no_handler");
                }
                case OK -> counted = ListenerMetrics.Result.OK;
            }
            return Decision.DELETE;
        } catch (ListenerDispatcher.BrokenMessage e) {
            log.atError().addKeyValue("event", "listener.broken").addKeyValue("queue", queue).addKeyValue("type", type)
                    .addKeyValue("eventId", eventId).addKeyValue("receiveCount", receiveCount)
                    .addKeyValue("error", error(e)).log("listener.broken");
            lastTry(queue, type, eventId, receiveCount);
            return Decision.KEEP;
        } catch (RuntimeException e) {
            log.atWarn().addKeyValue("event", "listener.failed").addKeyValue("queue", queue).addKeyValue("type", type)
                    .addKeyValue("eventId", eventId).addKeyValue("receiveCount", receiveCount)
                    .addKeyValue("error", error(e)).log("listener.failed");
            lastTry(queue, type, eventId, receiveCount);
            return databaseDown(e) ? Decision.KEEP_DATABASE_DOWN : Decision.KEEP;
        } finally {
            metrics.counted(queue, type, counted, java.time.Duration.ofNanos(System.nanoTime() - start));
        }
    }

    /** The database can't be reached (no connection, no transaction): not the handler's fault. */
    static boolean databaseDown(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof org.springframework.transaction.CannotCreateTransactionException
                    || cause instanceof org.springframework.dao.DataAccessResourceFailureException
                    || cause instanceof java.sql.SQLTransientConnectionException
                    || cause instanceof java.sql.SQLNonTransientConnectionException) {
                return true;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return false;
    }

    /** On its last try the message goes to the DLQ next: say so (the DLQ alert of PLT-17 follows). */
    private void lastTry(String queue, String type, String eventId, int receiveCount) {
        if (receiveCount >= contract.maxReceiveCount(queue)) {
            log.atError().addKeyValue("event", "listener.to_dlq").addKeyValue("queue", queue).addKeyValue("type", type)
                    .addKeyValue("eventId", eventId).addKeyValue("receiveCount", receiveCount)
                    .log("listener.to_dlq: moving to the DLQ after this try");
        }
    }

    /** The exception's class and message, at most 500 characters. */
    static String error(Throwable e) {
        Throwable shown = e instanceof java.lang.reflect.UndeclaredThrowableException u && u.getCause() != null
                ? u.getCause() : e;
        String text = shown.getClass().getSimpleName() + (shown.getMessage() == null ? "" : ": " + shown.getMessage());
        return text.length() <= MAX_ERROR ? text : text.substring(0, MAX_ERROR);
    }
}
