package com.sparta.platform.conventions;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

import com.sparta.platform.conventions.IdempotencyStore.StoredReply;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Idempotency records in the service's Redis (CON-04), for operations that write no database rows (ACC-03 start
 * sign-up): {@code idem:{scope}:{owner}:{key}} = {@code {requestHash, status, replyStatus, replyBody}}.
 *
 * <p>There is no transaction shared with the work, so:
 * <ul>
 *   <li>IN_PROGRESS lives only {@link #IN_PROGRESS_TTL}: if the pod dies mid-request, the key frees itself instead of
 *       blocking the client for 24 h. It is longer than the gateway timeout (10 s), so a request still running is
 *       never run a second time.</li>
 *   <li>DONE (the reply) lives shared.idempotency.retention-hours (24 h), then Redis drops it: no purge job.</li>
 *   <li>{@link #complete} and {@link #forget} change the key only while it still holds this request's IN_PROGRESS
 *       value (one atomic script each), so they never touch another request's record.</li>
 * </ul>
 * A second request while the first runs is REQUEST_IN_PROGRESS at once: Redis has no lock to wait on. The key and the
 * reply bodies are never logged.
 */
public final class RedisIdempotencyStore {

    static final Duration IN_PROGRESS_TTL = Duration.ofSeconds(60);
    static final String IN_PROGRESS = "IN_PROGRESS";
    static final String DONE = "DONE";

    /** Replace the value with the reply (and its 24 h) only if it is still ours. */
    private static final RedisScript<Long> COMPLETE = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              redis.call('SET', KEYS[1], ARGV[2], 'EX', ARGV[3])
              return 1
            end
            return 0""", Long.class);

    /** Delete the value only if it is still ours. */
    private static final RedisScript<Long> FORGET = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('DEL', KEYS[1])
            end
            return 0""", Long.class);

    /** The stored value, with the field names of the spec. */
    record Value(String requestHash, String status, Integer replyStatus, String replyBody) {
    }

    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final Duration retention;

    public RedisIdempotencyStore(StringRedisTemplate redis, JsonMapper json, Duration retention) {
        if (retention.compareTo(IN_PROGRESS_TTL) <= 0) {
            throw new IllegalArgumentException("the idempotency retention must be longer than " + IN_PROGRESS_TTL);
        }
        this.redis = redis;
        this.json = json;
        this.retention = retention;
    }

    static String key(IdempotencyRecord record) {
        return "idem:" + record.scope() + ":" + record.owner() + ":" + record.key();
    }

    /**
     * Takes the key, or finds what an earlier request left: as {@link IdempotencyStore#claim}, without waiting.
     *
     * @return empty the first time (run, then {@link #complete} or {@link #forget}); the stored reply otherwise
     */
    public Optional<StoredReply> claim(IdempotencyRecord record) {
        String key = key(record);
        if (Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key, inProgress(record), IN_PROGRESS_TTL))) {
            return Optional.empty();
        }
        String found = redis.opsForValue().get(key);
        if (found == null) {
            throw new SpartaException(ErrorCode.REQUEST_IN_PROGRESS);   // it expired just now: retry in a moment
        }
        Value value;
        try {
            value = json.readValue(found, Value.class);
        } catch (JacksonException e) {
            throw new IllegalStateException("an idempotency record in Redis can't be read: " + record);
        }
        if (!record.requestHash().equals(value.requestHash())) {
            throw new SpartaException(ErrorCode.IDEMPOTENCY_KEY_REUSED);
        }
        if (!DONE.equals(value.status()) || value.replyStatus() == null) {
            throw new SpartaException(ErrorCode.REQUEST_IN_PROGRESS);
        }
        return Optional.of(new StoredReply(value.replyStatus(), value.replyBody()));
    }

    /** Stores the reply for the retention, if the key is still this request's (it may have expired after 60 s). */
    public void complete(IdempotencyRecord record, int replyStatus, String replyBody) {
        if (replyStatus < 100 || replyStatus > 599) {
            throw new IllegalArgumentException("replyStatus must be an HTTP status: " + replyStatus);
        }
        if (replyBody != null && replyBody.getBytes(StandardCharsets.UTF_8).length > IdempotencyStore.MAX_REPLY_BYTES) {
            throw new IllegalArgumentException("the reply of " + record.scope() + " is over "
                    + IdempotencyStore.MAX_REPLY_BYTES + " bytes; idempotent operations keep small replies");
        }
        String done = json.writeValueAsString(new Value(record.requestHash(), DONE, replyStatus, replyBody));
        Long changed = redis.execute(COMPLETE, List.of(key(record)), inProgress(record), done,
                String.valueOf(retention.toSeconds()));
        if (changed == null || changed != 1) {
            throw new IllegalStateException("the IN_PROGRESS record of " + record.scope()
                    + " is gone (claimed more than " + IN_PROGRESS_TTL.toSeconds() + " s ago?)");
        }
    }

    /** Removes this request's IN_PROGRESS record after an unexpected error, so a retry runs again. */
    public void forget(IdempotencyRecord record) {
        redis.execute(FORGET, List.of(key(record)), inProgress(record));
    }

    private String inProgress(IdempotencyRecord record) {
        return json.writeValueAsString(new Value(record.requestHash(), IN_PROGRESS, null, null));
    }
}
