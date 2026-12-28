package com.sparta.gateway;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import com.sparta.gateway.RateLimits.Bucket;
import com.sparta.gateway.RateLimits.Decision;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import reactor.core.publisher.Mono;

/**
 * The shared rate limiter (GW-03): one call of redis/rate_limit.lua in Gateway Redis per request checks and counts
 * all of its buckets, so every gateway pod sees the same counts and exactly the limit passes (AC-3). Keys
 * rl:{bucket}:{minute} live 120 s. A call that takes longer than gateway.rate-limit.redis-timeout-ms fails with a
 * TimeoutException; the in-memory fallback then decides (GW-03 resilience).
 */
@Component
public class RedisRateLimiter {

    static final String PREFIX = "rl:";
    static final long KEY_TTL_MS = 120_000;

    @SuppressWarnings("rawtypes")   // Redis returns a list of numbers
    private static final RedisScript<List> SCRIPT =
            RedisScript.of(new ClassPathResource("redis/rate_limit.lua"), List.class);

    private final ReactiveStringRedisTemplate redis;
    private final Duration timeout;

    public RedisRateLimiter(ReactiveStringRedisTemplate redis,
            @Value("${sparta.gateway.rate-limit.redis-timeout-ms}") long timeoutMs) {
        this.redis = redis;
        this.timeout = Duration.ofMillis(timeoutMs);
    }

    /** Checks and, when allowed, counts the request in every bucket, at the gateway's time nowMs. */
    public Mono<Decision> check(List<Bucket> buckets, long nowMs) {
        if (buckets.isEmpty()) {
            return Mono.error(new IllegalArgumentException("a request with no bucket is not rate-limited"));
        }
        long minute = SlidingWindow.minute(nowMs);
        List<String> keys = new ArrayList<>();
        List<String> args = new ArrayList<>(List.of(Long.toString(nowMs), Long.toString(SlidingWindow.WINDOW_MS),
                Long.toString(KEY_TTL_MS)));
        for (Bucket bucket : buckets) {
            keys.add(key(bucket, minute));
            keys.add(key(bucket, minute - 1));
            args.add(Integer.toString(bucket.limit()));
        }
        return redis.execute(SCRIPT, keys, args).next().map(RedisRateLimiter::decision).timeout(timeout);
    }

    /**
     * Connects and loads the script before the first request (a cold JVM needs longer than the 50 ms timeout for
     * that): the script with no bucket counts nothing.
     */
    public Mono<Decision> warmUp(Duration wait) {
        long now = System.currentTimeMillis();
        return redis.execute(SCRIPT, List.of(), List.of(Long.toString(now), Long.toString(SlidingWindow.WINDOW_MS),
                Long.toString(KEY_TTL_MS))).next().map(RedisRateLimiter::decision).timeout(wait);
    }

    static String key(Bucket bucket, long minute) {
        return PREFIX + bucket.name() + ":" + minute;
    }

    @SuppressWarnings("rawtypes")
    private static Decision decision(List reply) {
        return new Decision(number(reply, 0) == 1, (int) number(reply, 1), number(reply, 2), number(reply, 3),
                (int) number(reply, 4) - 1);
    }

    @SuppressWarnings("rawtypes")
    private static long number(List reply, int index) {
        return ((Number) reply.get(index)).longValue();
    }
}
