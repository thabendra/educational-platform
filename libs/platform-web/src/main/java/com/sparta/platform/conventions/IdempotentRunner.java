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
 * Runs an idempotent operation (CON-04 main flow), for any channel: claim the key, run the work, store the reply,
 * all in one transaction; or give back the stored reply. The channel (REST, gRPC) says how its replies are stored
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
    private final JsonMapper json;
    private final MeterRegistry meters;

    public IdempotentRunner(IdempotencyStore store, PlatformTransactionManager transactions, JsonMapper json,
            MeterRegistry meters) {
        this.store = store;
        this.inTransaction = new TransactionTemplate(transactions);
        this.inNewTransaction = new TransactionTemplate(transactions);
        this.inNewTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.json = json;
        this.meters = meters;
    }

    /** The work's result, done once per key; or the stored result of the first time (a stored error is thrown). */
    public <T> T run(IdempotencyRecord record, Supplier<T> work, Replies<T> replies) {
        var failure = new SpartaException[1];
        try {
            return inTransaction.execute(status -> {
                Optional<StoredReply> earlier = claim(record);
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

    private Optional<StoredReply> claim(IdempotencyRecord record) {
        try {
            return store.claim(record);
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
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", e.code().name());
        error.put("field", e.field());
        error.put("details", e.details());
        String body = json.writeValueAsString(error);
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

    private void count(IdempotencyRecord record, String result) {
        meters.counter(METRIC, "scope", record.scope(), "result", result).increment();
    }
}
