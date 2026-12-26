package com.sparta.platform.conventions;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.sparta.platform.conventions.IdempotencyStore.StoredReply;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.Retry;
import com.sparta.platform.core.error.SpartaException;

import io.micrometer.core.instrument.MeterRegistry;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs an idempotent operation (CON-04 main flow), for any channel and either store: claim the key, run the work,
 * store the reply (in the database: all in one transaction); or give back the stored reply. The channel (REST, gRPC) says how its replies are stored
 * and rebuilt ({@link Replies}).
 *
 * <ul>
 *   <li>A business error ({@code SpartaException} with retry NO, e.g. USERNAME_TAKEN): the work rolls back, then the
 *       error is stored as the reply in a short transaction of its own, so a retry gets the same error without
 *       running again (step 6).</li>
 *   <li>Any other error, including errors worth retrying (retry LATER, such as SERVICE_UNAVAILABLE): everything rolls
 *       back and no record stays, so a retry runs again.</li>
 * </ul>
 *
 * Metric {@code idempotency_replays_total{scope, result=replayed|reused_key|in_progress}}; log
 * {@code idempotency.reused_key} (scope only, never the key or bodies; the request id comes from the log context).
 */
public final class IdempotentRunner {

    /** Prometheus shows it as idempotency_replays_total. */
    static final String METRIC = "idempotency.replays";
    private static final Logger log = LoggerFactory.getLogger(IdempotentRunner.class);
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };

    /** How a channel stores a successful result and rebuilds it from the stored reply. */
    public interface Replies<T> {

        StoredReply store(T result);

        T replay(StoredReply reply);
    }

    private final IdempotencyStore store;
    private final TransactionTemplate inTransaction;
    private final TransactionTemplate inNewTransaction;
    private final RedisIdempotencyStore redis;
    private final JsonMapper json;
    private final MeterRegistry meters;

    /**
     * @param store        the database store, or null in a service without a database (then also no transactions)
     * @param transactions the database's transactions, or null without a database
     * @param redis        the Redis store, or null in a service without Redis
     */
    public IdempotentRunner(IdempotencyStore store, PlatformTransactionManager transactions,
            RedisIdempotencyStore redis, JsonMapper json, MeterRegistry meters) {
        this.store = store;
        this.inTransaction = transactions == null ? null : new TransactionTemplate(transactions);
        this.inNewTransaction = transactions == null ? null : new TransactionTemplate(transactions);
        if (inNewTransaction != null) {
            inNewTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        }
        this.redis = redis;
        this.json = json;
        this.meters = meters;
    }

    /**
     * The work's result, done once per key; or the stored result of the first time (a stored error is thrown).
     * {@code where} is the annotation's store; start-up has checked that the service has it.
     */
    public <T> T run(IdempotencyRecord record, Idempotent.Store where, Supplier<T> work, Replies<T> replies) {
        if (where == Idempotent.Store.REDIS) {
            if (redis == null) {
                throw new IllegalStateException("no Redis idempotency store in this service");
            }
            return runInRedis(record, work, replies);
        }
        if (store == null || inTransaction == null) {
            throw new IllegalStateException("no database idempotency store in this service");
        }
        return runInDatabase(record, work, replies);
    }

    private <T> T runInDatabase(IdempotencyRecord record, Supplier<T> work, Replies<T> replies) {
        var failure = new SpartaException[1];
        try {
            return inTransaction.execute(status -> {
                Optional<StoredReply> earlier = claim(record, () -> store.claim(record));
                if (earlier.isPresent()) {
                    count(record, "replayed");
                    return replay(earlier.get(), replies);
                }
                T result;
                try {
                    result = work.get();
                } catch (SpartaException e) {
                    failure[0] = e;
                    throw e;   // the work rolls back
                }
                StoredReply reply = replies.store(result);
                store.complete(record, reply.status(), reply.body());
                return result;
            });
        } catch (SpartaException e) {
            if (e == failure[0] && e.code().retry() == Retry.NO) {
                keepError(record, e);
            }
            throw e;
        }
    }

    /**
     * Redis: the record and the work are separate writes. A business error is stored as the reply; any other error
     * removes the IN_PROGRESS record, so a retry runs again. If the reply can't be stored after the work, the work
     * stays done and a retry runs it again: the spec accepts this for operations that write no rows.
     */
    private <T> T runInRedis(IdempotencyRecord record, Supplier<T> work, Replies<T> replies) {
        Optional<StoredReply> earlier = claim(record, () -> redis.claim(record));
        if (earlier.isPresent()) {
            count(record, "replayed");
            return replay(earlier.get(), replies);
        }
        T result;
        try {
            result = work.get();
        } catch (SpartaException e) {
            if (e.code().retry() == Retry.NO) {
                redis.complete(record, e.code().httpStatus(), errorBody(e));
            } else {
                redis.forget(record);
            }
            throw e;
        } catch (RuntimeException | Error e) {
            redis.forget(record);
            throw e;
        }
        try {
            StoredReply reply = replies.store(result);
            redis.complete(record, reply.status(), reply.body());
        } catch (RuntimeException e) {
            redis.forget(record);
            throw e;
        }
        return result;
    }

    private Optional<StoredReply> claim(IdempotencyRecord record, Supplier<Optional<StoredReply>> claim) {
        try {
            return claim.get();
        } catch (SpartaException e) {
            if (e.code() == ErrorCode.IDEMPOTENCY_KEY_REUSED) {
                count(record, "reused_key");
                log.atInfo().addKeyValue("event", "idempotency.reused_key").addKeyValue("scope", record.scope())
                        .log("idempotency.reused_key");
            } else if (e.code() == ErrorCode.REQUEST_IN_PROGRESS) {
                count(record, "in_progress");
            }
            throw e;
        }
    }

    private <T> T replay(StoredReply reply, Replies<T> replies) {
        if (reply.status() >= 400) {
            Map<String, Object> error = json.readValue(reply.body(), MAP);
            @SuppressWarnings("unchecked")
            Map<String, Object> details = (Map<String, Object>) error.get("details");
            throw new SpartaException(ErrorCode.valueOf((String) error.get("code")), (String) error.get("field"),
                    details);
        }
        return replies.replay(reply);
    }

    /** Step 6: the business error becomes the stored reply. If another request took the key meanwhile, it wins. */
    private void keepError(IdempotencyRecord record, SpartaException e) {
        String body = errorBody(e);
        try {
            inNewTransaction.executeWithoutResult(status -> {
                if (store.claim(record).isEmpty()) {
                    store.complete(record, e.code().httpStatus(), body);
                }
            });
        } catch (SpartaException raced) {
            // Another request with this key is running or was stored first: the client still gets this error now.
        }
    }

    /** A business error as a stored reply: its code, field and details; replayed as the same SpartaException. */
    private String errorBody(SpartaException e) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", e.code().name());
        error.put("field", e.field());
        error.put("details", e.details());
        return json.writeValueAsString(error);
    }

    private void count(IdempotencyRecord record, String result) {
        meters.counter(METRIC, "scope", record.scope(), "result", result).increment();
    }
}
