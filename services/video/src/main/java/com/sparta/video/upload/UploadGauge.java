package com.sparta.video.upload;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * video_uploads_in_progress (VID-02 observability, PLT-17): the rows in uploads, counted every 60 s, so a scrape never
 * waits for the database. Every pod counts on its own and reports the same number; a dashboard takes the max. The
 * database down: the last count stays, and a failed count is logged at DEBUG only (no line a minute).
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class UploadGauge implements SmartLifecycle {

    static final String GAUGE = "video.uploads.in_progress";
    static final Duration COUNT_PERIOD = Duration.ofSeconds(60);

    private static final Logger log = LoggerFactory.getLogger(UploadGauge.class);

    private final JdbcTemplate sql;
    private final Duration period;
    private final AtomicLong uploads = new AtomicLong();
    private ScheduledExecutorService timer;

    @Autowired
    public UploadGauge(JdbcTemplate sql, MeterRegistry meters) {
        this(sql, meters, COUNT_PERIOD);
    }

    UploadGauge(JdbcTemplate sql, MeterRegistry meters, Duration period) {
        this.sql = sql;
        this.period = period;
        Gauge.builder(GAUGE, uploads, AtomicLong::get)
                .description("Uploads running (rows in uploads), counted every 60 s").register(meters);
    }

    /** One count now; the timer calls it. A failure keeps the last count. */
    void count() {
        try {
            Long n = sql.queryForObject("SELECT count(*) FROM uploads", Long.class);
            uploads.set(n == null ? 0 : n);
        } catch (RuntimeException e) {
            log.debug("video_uploads_in_progress not counted: {}", e.getClass().getSimpleName());
        }
    }

    long value() {
        return uploads.get();
    }

    @Override
    public synchronized void start() {
        timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("upload-gauge")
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
