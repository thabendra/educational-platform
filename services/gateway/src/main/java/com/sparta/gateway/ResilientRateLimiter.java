package com.sparta.gateway;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import com.sparta.gateway.RateLimits.Bucket;
import com.sparta.gateway.RateLimits.Decision;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import reactor.core.publisher.Mono;

/**
 * The rate limiter the filter uses (GW-03 resilience, NFR-RE-05): Gateway Redis when it answers, else this pod's
 * memory with the same numbers; the limits are never off. A circuit breaker stops trying Redis after 5 failures in a
 * row for 30 s (then one try), so an outage costs no 50 ms per request. While memory decides, the gauge
 * gateway_rate_limit_fallback is 1 and a WARN is logged at most once a minute.
 *
 * <p>At start-up, before the pod is ready, one call connects to Redis and loads the script (a cold JVM needs more
 * than 50 ms for that, found in GW-03 step 2); if it fails, the breaker and the memory cover the first requests.
 */
@Component
public class ResilientRateLimiter implements ApplicationRunner {

    static final String FALLBACK_GAUGE = "gateway.rate_limit_fallback";
    static final int FAILURES_IN_A_ROW = 5;
    static final Duration OPEN_FOR = Duration.ofSeconds(30);
    static final Duration WARM_UP_WAIT = Duration.ofSeconds(2);

    private static final Logger log = LoggerFactory.getLogger(ResilientRateLimiter.class);

    private final RedisRateLimiter redis;
    private final InMemoryRateLimiter memory = new InMemoryRateLimiter();
    private final CircuitBreaker breaker;
    private final AtomicInteger fallback = new AtomicInteger();
    private final AtomicLong warnedMinute = new AtomicLong(Long.MIN_VALUE);

    @Autowired
    public ResilientRateLimiter(RedisRateLimiter redis, MeterRegistry meters) {
        this(redis, meters, OPEN_FOR);
    }

    ResilientRateLimiter(RedisRateLimiter redis, MeterRegistry meters, Duration openFor) {
        this.redis = redis;
        this.breaker = CircuitBreaker.of("gateway->gateway-redis", CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(FAILURES_IN_A_ROW)
                .minimumNumberOfCalls(FAILURES_IN_A_ROW)
                .failureRateThreshold(100)
                .waitDurationInOpenState(openFor)
                .permittedNumberOfCallsInHalfOpenState(1)
                .maxWaitDurationInHalfOpenState(openFor)   // a try that never ends must not keep it half-open
                .build());
        Gauge.builder(FALLBACK_GAUGE, fallback, AtomicInteger::get)
                .description("1 while the rate limits run in this pod's memory (Gateway Redis unreachable)")
                .register(meters);
    }

    /** Checks and counts the request: in Redis, or in memory when Redis can't answer. Never fails. */
    public Mono<Decision> check(List<Bucket> buckets, long nowMs) {
        if (!breaker.tryAcquirePermission()) {
            return Mono.fromSupplier(() -> inMemory(buckets, nowMs, null));
        }
        long start = System.nanoTime();
        return redis.check(buckets, nowMs)
                .doOnNext(d -> {
                    breaker.onSuccess(System.nanoTime() - start, TimeUnit.NANOSECONDS);
                    fallback.set(0);
                })
                .doOnCancel(breaker::releasePermission)
                .onErrorResume(e -> {
                    breaker.onError(System.nanoTime() - start, TimeUnit.NANOSECONDS, e);
                    return Mono.fromSupplier(() -> inMemory(buckets, nowMs, e));
                });
    }

    private Decision inMemory(List<Bucket> buckets, long nowMs, Throwable cause) {
        fallback.set(1);
        long minute = SlidingWindow.minute(nowMs);
        long last = warnedMinute.get();
        if (last != minute && warnedMinute.compareAndSet(last, minute)) {
            log.atWarn().addKeyValue("event", "gateway.rate_limit_fallback")
                    .addKeyValue("breaker", breaker.getState().name())
                    .addKeyValue("error", cause == null ? null : cause.getClass().getSimpleName())
                    .log("gateway.rate_limit_fallback");
        }
        return memory.check(buckets, nowMs);
    }

    /** The warm-up, before the pod is ready; a failure is only logged. */
    @Override
    public void run(ApplicationArguments args) {
        try {
            redis.warmUp(WARM_UP_WAIT).block(WARM_UP_WAIT.plusSeconds(1));
        } catch (RuntimeException e) {
            log.atWarn().addKeyValue("event", "gateway.rate_limit_warm_up_failed")
                    .addKeyValue("error", e.getClass().getSimpleName()).log("gateway.rate_limit_warm_up_failed");
        }
    }

    CircuitBreaker.State state() {
        return breaker.getState();
    }
}
