package com.sparta.account.session;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * account_sessions_active (ACC-02 observability): about how many sessions exist, counted every 60 s with SCAN over
 * session:* (in batches, never blocking Redis like KEYS would). Every pod counts on its own and reports the same
 * number; a dashboard takes the max. Sessions that end between two counts are still in the number: approximate, as
 * the spec says. Redis down: the last count stays, and a failed count is logged at DEBUG only (no line a minute).
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class SessionGauge implements SmartLifecycle {

    static final String GAUGE = "account.sessions.active";
    static final Duration COUNT_PERIOD = Duration.ofSeconds(60);
    /** SCAN's batch size: a hint to Redis of how many keys to look at per call. */
    static final int BATCH = 1000;

    private static final Logger log = LoggerFactory.getLogger(SessionGauge.class);

    private final StringRedisTemplate redis;
    private final Duration period;
    private final AtomicLong sessions = new AtomicLong();
    private ScheduledExecutorService timer;

    @Autowired
    public SessionGauge(StringRedisTemplate redis, MeterRegistry meters) {
        this(redis, meters, COUNT_PERIOD);
    }

    SessionGauge(StringRedisTemplate redis, MeterRegistry meters, Duration period) {
        this.redis = redis;
        this.period = period;
        Gauge.builder(GAUGE, sessions, AtomicLong::get)
                .description("Sessions in Account Redis, counted every 60 s (approximate)").register(meters);
    }

    /** One count now; the timer calls it. A failure keeps the last count. */
    void count() {
        try (Cursor<String> keys = redis.scan(ScanOptions.scanOptions().match("session:*").count(BATCH).build())) {
            long n = 0;
            while (keys.hasNext()) {
                keys.next();
                n++;
            }
            sessions.set(n);
        } catch (RuntimeException e) {
            log.debug("account_sessions_active not counted: {}", e.getClass().getSimpleName());
        }
    }

    long value() {
        return sessions.get();
    }

    @Override
    public synchronized void start() {
        timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("session-gauge")
                .factory());
        timer.scheduleWithFixedDelay(this::count, 0, period.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public synchronized void stop() {
        if (timer != null) {
            timer.shutdownNow();
            timer = null;
        }
    }

    @Override
    public synchronized boolean isRunning() {
        return timer != null;
    }
}
