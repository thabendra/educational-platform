package com.sparta.platform.conventions;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

import org.springframework.dao.DataAccessException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.sql.SqlFiles;

/**
 * The idempotency_record table of a service (CON-04, NFR-DI-02). Both calls run in the operation's own transaction,
 * so the record and the work are saved together or not at all:
 *
 * <pre>{@code
 * Optional<StoredReply> earlier = store.claim(record);   // in the transaction, before the work
 * if (earlier.isPresent()) return earlier.get();         // the same reply again, nothing done twice
 * Reply reply = doTheWork();
 * store.complete(record, 201, json(reply));              // still in the transaction, just before the commit
 * }</pre>
 *
 * The SQL is in {@code sql/web/}. The key and the reply bodies are never logged or put in an error message.
 */
public final class IdempotencyStore {

    /** Stored replies are small (edge case of CON-04): operations with big replies are reads, never idempotent. */
    public static final int MAX_REPLY_BYTES = 16 * 1024;

    /** PostgreSQL: the statement timeout cancelled the statement, or a lock_timeout ran out. */
    private static final List<String> WAITED_TOO_LONG = List.of("57014", "55P03");

    /** The reply stored for a key: its HTTP status and its JSON body (null when the reply has none, as with 204). */
    public record StoredReply(int status, String body) {

        @Override
        public String toString() {
            return "StoredReply[status=" + status + "]";   // never the body
        }
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final SqlFiles sql;

    public IdempotencyStore(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.sql = SqlFiles.load(IdempotencyStore.class, "sql/web", "claim", "find", "complete");
    }

    /**
     * Takes the key for this request, or finds what an earlier request with the same key left.
     *
     * @return empty the first time (run the operation, then {@link #complete}); the stored reply when the same
     *         request was already done
     * @throws SpartaException {@code IDEMPOTENCY_KEY_REUSED} when the key was used with other details;
     *         {@code REQUEST_IN_PROGRESS} when the first request with this key is still running (also when this
     *         one waited for it longer than the statement timeout). The transaction must then roll back.
     */
    public Optional<StoredReply> claim(IdempotencyRecord record) {
        requireTransaction();
        MapSqlParameterSource params = params(record).addValue("requestHash", record.requestHash());
        int inserted;
        try {
            inserted = jdbc.update(sql.get("claim"), params);
        } catch (DataAccessException e) {
            if (waitedTooLong(e)) {
                throw new SpartaException(ErrorCode.REQUEST_IN_PROGRESS);
            }
            throw e;
        }
        if (inserted == 1) {
            return Optional.empty();
        }
        List<Row> rows = jdbc.query(sql.get("find"), params, (rs, n) -> new Row(rs.getString("request_hash"),
                rs.getString("status"), (Integer) rs.getObject("reply_status"), rs.getString("reply_body")));
        if (rows.isEmpty()) {
            // Purged between the two statements (only past the retention): the caller retries later as new.
            throw new SpartaException(ErrorCode.REQUEST_IN_PROGRESS);
        }
        Row row = rows.getFirst();
        if (!row.requestHash().equals(record.requestHash())) {
            throw new SpartaException(ErrorCode.IDEMPOTENCY_KEY_REUSED);
        }
        if (!"DONE".equals(row.status())) {
            throw new SpartaException(ErrorCode.REQUEST_IN_PROGRESS);
        }
        return Optional.of(new StoredReply(row.replyStatus(), row.replyBody()));
    }

    /**
     * Stores the reply of a request claimed in this transaction and marks it DONE.
     *
     * @param replyStatus the HTTP status of the reply (100 to 599)
     * @param replyBody   the reply's JSON, or null for none; at most {@value #MAX_REPLY_BYTES} bytes
     */
    public void complete(IdempotencyRecord record, int replyStatus, String replyBody) {
        requireTransaction();
        if (replyStatus < 100 || replyStatus > 599) {
            throw new IllegalArgumentException("replyStatus must be an HTTP status: " + replyStatus);
        }
        if (replyBody != null && replyBody.getBytes(StandardCharsets.UTF_8).length > MAX_REPLY_BYTES) {
            throw new IllegalArgumentException("the reply of " + record.scope() + " is over " + MAX_REPLY_BYTES
                    + " bytes; idempotent operations keep small replies");
        }
        int updated = jdbc.update(sql.get("complete"), params(record)
                .addValue("replyStatus", replyStatus)
                .addValue("replyBody", replyBody));
        if (updated != 1) {
            throw new IllegalStateException("no IN_PROGRESS record of " + record.scope()
                    + " to complete: claim it first, in the same transaction");
        }
    }

    private record Row(String requestHash, String status, Integer replyStatus, String replyBody) {
    }

    private static MapSqlParameterSource params(IdempotencyRecord record) {
        return new MapSqlParameterSource()
                .addValue("scope", record.scope())
                .addValue("owner", record.owner())
                .addValue("key", record.key());
    }

    private static void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException(
                    "idempotency_record is written in the operation's transaction, never on its own");
        }
    }

    private static boolean waitedTooLong(DataAccessException e) {
        if (e instanceof QueryTimeoutException) {
            return true;
        }
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && WAITED_TOO_LONG.contains(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }
}
