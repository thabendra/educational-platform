package com.sparta.video.delete;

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
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * video_delete_jobs_pending (VID-16 observability): the rows in delete_jobs, counted every 60 s as video_uploads_in
 * _progress is, so a scrape never waits for the database. Every pod reports the same number; a dashboard takes the
 * max. The database down: the last count stays, and a failed count is logged at DEBUG only.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class DeleteGauge implements SmartLifecycle {

    static final String GAUGE = "video.delete.jobs.pending";
    static final Duration COUNT_PERIOD = Duration.ofSeconds(60);

    private static final Logger log = LoggerFactory.getLogger(DeleteGauge.class);

    private final DeleteStore store;
    private final Duration period;
    private final AtomicLong pending = new AtomicLong();
    private ScheduledExecutorService timer;

    @Autowired
    public DeleteGauge(DeleteStore store, MeterRegistry meters) {
        this(store, meters, COUNT_PERIOD);
    }

    DeleteGauge(DeleteStore store, MeterRegistry meters, Duration period) {
        this.store = store;
        this.period = period;
        Gauge.builder(GAUGE, pending, AtomicLong::get)
                .description("Deleted videos whose files are still to delete (rows in delete_jobs), counted every 60 s")
                .register(meters);
    }

    /** One count now; the timer calls it. A failure keeps the last count. */
    public void count() {
        try {
            pending.set(store.pending());
        } catch (RuntimeException e) {
            log.debug("video_delete_jobs_pending not counted: {}", e.getClass().getSimpleName());
        }
    }

    long value() {
        return pending.get();
    }

    @Override
    public synchronized void start() {
        timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("delete-gauge")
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
