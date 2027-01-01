package com.sparta.video.home;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;

/**
 * The first Latest page in Video Redis (VID-13, §6.2): {@code feed:latest:p1} and its build lock
 * {@code lock:feed:latest:p1}, read and written by two Lua scripts, so each step is one call.
 *
 * <ul>
 *   <li>feed_get: a value younger than redis-fresh-sec is HIT. An older one (it lives redis-keep-sec) is STALE; the
 *       caller that also takes the free lock gets REFRESH and builds it again in the background. No value: the caller
 *       that takes the lock (SET NX PX lock-ttl-ms, a random token) gets BUILD, the others WAIT. The age comes from
 *       the key's remaining life (PTTL), so the pods' clocks don't matter.</li>
 *   <li>feed_put: writes the value for redis-keep-sec and deletes the lock only if it still holds the caller's token
 *       (a builder slower than the lock's 3 s can't free another's lock).</li>
 * </ul>
 *
 * Each call waits at most 50 ms; 5 failures in a row open a breaker for 30 s (D163 a). Then {@link Down} is thrown at
 * once and {@link FeedCache} uses its own copy and the database. At the start the scripts and the connection are
 * warmed once without that limit, so a new pod's first calls don't open the breaker.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class FeedRedis implements AutoCloseable {

    public static final String VALUE = "feed:latest:p1";
    static final String LOCK = "lock:feed:latest:p1";
    static final Duration TIMEOUT = Duration.ofMillis(50);
    static final int BREAKER_IN_A_ROW = 5;
    static final Duration BREAKER_OPEN = Duration.ofSeconds(30);
    static final Duration WARM_MAX = Duration.ofSeconds(5);
    private static final List<String> WARM_KEYS = List.of("feed:warm", "lock:feed:warm");
    private static final Logger log = LoggerFactory.getLogger(FeedRedis.class);

    /** What feed_get found. */
    public enum State { HIT, STALE, REFRESH, BUILD, WAIT }

    /** feed_get's answer; {@code value} is null for BUILD and WAIT. */
    public record Got(State state, String value) {
    }

    /** Video Redis did not answer in time, failed, or its breaker is open. */
    public static final class Down extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Down(Throwable cause) {
            super("video redis unavailable", cause);
        }
    }

    // KEYS: value, lock. ARGV: token, lock ms, the remaining life above which the value is fresh (keep − fresh).
    static final RedisScript<String> FEED_GET = RedisScript.of("""
            local v = redis.call('GET', KEYS[1])
            if v then
              if redis.call('PTTL', KEYS[1]) > tonumber(ARGV[3]) then return 'HIT\\n' .. v end
              if redis.call('SET', KEYS[2], ARGV[1], 'NX', 'PX', ARGV[2]) then return 'REFRESH\\n' .. v end
              return 'STALE\\n' .. v
            end
            if redis.call('SET', KEYS[2], ARGV[1], 'NX', 'PX', ARGV[2]) then return 'BUILD' end
            return 'WAIT'
            """, String.class);

    // KEYS: value, lock. ARGV: the page, its life in ms, the token.
    static final RedisScript<Long> FEED_PUT = RedisScript.of("""
            redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
            if redis.call('GET', KEYS[2]) == ARGV[3] then redis.call('DEL', KEYS[2]) end
            return 1
            """, Long.class);

    // KEYS: lock. ARGV: the token. A failed build frees its lock at once.
    static final RedisScript<Long> RELEASE = RedisScript.of("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;
    private final FeedSettings.Feed settings;
    private final CircuitBreaker breaker = CircuitBreaker.of("video->redis-feed", CircuitBreakerConfig.custom()
            .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
            .slidingWindowSize(BREAKER_IN_A_ROW)
            .minimumNumberOfCalls(BREAKER_IN_A_ROW)
            .failureRateThreshold(100)
            .waitDurationInOpenState(BREAKER_OPEN)
            .permittedNumberOfCallsInHalfOpenState(1)
            .build());
    private final ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor();

    public FeedRedis(StringRedisTemplate redis, FeedSettings settings) {
        this.redis = redis;
        this.settings = settings.feed();
    }

    /** Loads the scripts and opens the connection once, outside the 50 ms limit and the breaker. */
    @EventListener(ApplicationReadyEvent.class)
    public void warm() {
        try {
            CompletableFuture.runAsync(() -> {
                redis.execute(FEED_GET, WARM_KEYS, "warm", "1000", "0");
                redis.execute(FEED_PUT, WARM_KEYS, "warm", "1000", "warm");
                redis.execute(RELEASE, List.of(WARM_KEYS.get(1)), "warm");
            }, calls).get(WARM_MAX.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException | TimeoutException e) {   // Redis not there yet: the breaker deals with it later
            log.atWarn().addKeyValue("event", "feed.warm_failed").addKeyValue("error", e.getClass().getSimpleName())
                    .log("feed.warm_failed");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public Got get(String token) {
        long freshAbove = (settings.redisKeepSec() - settings.redisFreshSec()) * 1000L;
        String answer = call(() -> redis.execute(FEED_GET, List.of(VALUE, LOCK), token,
                Integer.toString(settings.lockTtlMs()), Long.toString(freshAbove)));
        return parse(answer);
    }

    static Got parse(String answer) {
        int newline = answer.indexOf('\n');
        State state = State.valueOf(newline < 0 ? answer : answer.substring(0, newline));
        return new Got(state, newline < 0 ? null : answer.substring(newline + 1));
    }

    public void put(String page, String token) {
        call(() -> redis.execute(FEED_PUT, List.of(VALUE, LOCK), page,
                Long.toString(settings.redisKeepSec() * 1000L), token));
    }

    public void release(String token) {
        call(() -> redis.execute(RELEASE, List.of(LOCK), token));
    }

    /** The value as it is now, for the callers that wait for a build. */
    public Optional<String> peek() {
        return Optional.ofNullable(call(() -> redis.opsForValue().get(VALUE)));
    }

    /** Drops the value: the next caller builds the page again. */
    public void evict() {
        call(() -> redis.delete(VALUE));
    }

    private <T> T call(Supplier<T> command) {
        if (!breaker.tryAcquirePermission()) {
            throw new Down(null);
        }
        long start = System.nanoTime();
        try {
            T answer = CompletableFuture.supplyAsync(command, calls).get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            breaker.onSuccess(System.nanoTime() - start, TimeUnit.NANOSECONDS);
            return answer;
        } catch (TimeoutException | ExecutionException e) {
            breaker.onError(System.nanoTime() - start, TimeUnit.NANOSECONDS, e);
            throw new Down(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            breaker.releasePermission();
            throw new Down(e);
        }
    }

    @Override
    public void close() {
        calls.shutdownNow();
    }
}
