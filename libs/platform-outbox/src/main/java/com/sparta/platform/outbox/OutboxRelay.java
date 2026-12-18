package com.sparta.platform.outbox;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * The polling relay of every sending pod (PLT-04 main flow steps 4 to 7): claim due rows, send them, mark the
 * answer, then decide when to poll again. Every pod runs one (no leader); the claim keeps them apart.
 *
 * <ul>
 *   <li>nothing due: wait the poll interval;</li>
 *   <li>every row refused: wait retry-backoff-max (the broker is probably down: don't keep hitting it);</li>
 *   <li>a full batch with rows accepted: poll again at once (catch up after an outage);</li>
 *   <li>otherwise: wait the poll interval.</li>
 * </ul>
 * Refused rows wait per row: events doubling up to retry-backoff-max, emails 1, 5, 30 minutes then hourly until
 * they are given up after 24 h (§5.6). A database error is logged at most once a minute and the relay keeps trying. On shutdown it stops first: the
 * running batch is sent and marked, and no new batch is taken.
 */
public final class OutboxRelay implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private static final long WARN_EVERY_NANOS = Duration.ofMinutes(1).toNanos();

    private final OutboxStore store;
    private final OutboxSender sender;
    private final OutboxProperties settings;
    private final OutboxMetrics metrics;
    private final Backoff backoff;
    private final int batchSize;
    private final Duration lease;
    private final Duration pollInterval;
    private final Duration retryBackoffMax;

    /** Per row, when its last publish_failed WARN was written: at most one a minute (only the relay thread uses it). */
    private final Map<UUID, Long> warnedAt = new HashMap<>();
    private long pollWarnedAt = System.nanoTime() - WARN_EVERY_NANOS;

    private volatile CountDownLatch stopSignal = new CountDownLatch(0);
    private volatile Thread thread;

    OutboxRelay(OutboxStore store, OutboxSender sender, OutboxProperties settings, OutboxMetrics metrics) {
        this.store = store;
        this.sender = sender;
        this.settings = settings;
        this.metrics = metrics;
        this.batchSize = settings.batchSize();
        this.lease = settings.lease();
        this.pollInterval = settings.pollInterval();
        this.retryBackoffMax = settings.retryBackoffMax();
        this.backoff = new Backoff(settings.pollInterval(), settings.retryBackoffMax());
    }

    @Override
    public synchronized void start() {
        if (isRunning()) {
            return;
        }
        CountDownLatch signal = new CountDownLatch(1);
        stopSignal = signal;
        thread = Thread.ofVirtual().name("outbox-relay").start(() -> loop(signal));
        log.atInfo().addKeyValue("event", "outbox.relay_started").addKeyValue("pollIntervalMs", pollInterval.toMillis())
                .addKeyValue("batchSize", batchSize).log("outbox.relay_started");
    }

    private void loop(CountDownLatch signal) {
        try {
            while (signal.getCount() > 0) {
                Duration wait = pollOnce();
                if (signal.await(wait.toMillis(), TimeUnit.MILLISECONDS)) {
                    return;                                  // told to stop while waiting
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** One poll: claim, send, mark. Returns how long to wait before the next one. */
    Duration pollOnce() {
        List<OutboxRow> rows;
        try {
            rows = store.claim(batchSize, lease);
        } catch (RuntimeException e) {
            warnPollFailed("claim", e);
            return pollInterval;
        }
        if (rows.isEmpty()) {
            return pollInterval;
        }

        OutboxSender.Result result;
        try {
            result = sender.send(rows);
        } catch (RuntimeException e) {                       // the sender answers per row; this is a bug
            result = new OutboxSender.Result(Set.of(), refuseAll(rows, e));
        }

        List<OutboxStore.Refusal> refusals = new ArrayList<>();
        for (OutboxRow row : rows) {
            String error = result.refused().get(row.id());
            if (error != null) {
                refusals.add(refusal(row, error));
            }
        }
        List<OutboxStore.GivenUp> givenUp;
        try {
            givenUp = store.mark(result.accepted(), refusals);
        } catch (RuntimeException e) {
            // Not marked: the rows' lease runs out and they are sent again (at least once).
            warnPollFailed("mark", e);
            return pollInterval;
        }
        warnRefused(rows, result);
        count(rows, result);
        givenUp.forEach(row -> {
            warnEmailFailed(row);
            metrics.emailFailed();
        });

        if (result.accepted().isEmpty()) {
            return retryBackoffMax;                          // everything failed: give the broker a rest
        }
        return rows.size() == batchSize ? Duration.ZERO : pollInterval;
    }

    /**
     * Events: doubling from the poll interval up to retry-backoff-max, forever. Emails (§5.6): 1, 5, 30 minutes,
     * then hourly, and given up email-give-up-hours after they were written.
     */
    private OutboxStore.Refusal refusal(OutboxRow row, String error) {
        if (row.destination().startsWith("email:")) {
            return new OutboxStore.Refusal(row.id(), error, settings.emailRetryAfter(row.attempts()),
                    settings.emailGiveUp());
        }
        return new OutboxStore.Refusal(row.id(), error, backoff.after(row.attempts()));
    }

    /** outbox_publish_total{destination, result}: the broker's answer, counted per destination. */
    private void count(List<OutboxRow> rows, OutboxSender.Result result) {
        Map<String, int[]> byDestination = new HashMap<>();             // destination → {ok, failed}
        for (OutboxRow row : rows) {
            int[] counts = byDestination.computeIfAbsent(row.destination(), key -> new int[2]);
            counts[result.accepted().contains(row.id()) ? 0 : 1]++;
        }
        byDestination.forEach((destination, counts) -> {
            if (counts[0] > 0) {
                metrics.published(destination, counts[0]);
            }
            if (counts[1] > 0) {
                metrics.refused(destination, counts[1]);
            }
        });
    }

    /** outbox.email_failed: the row is given up for good (PLT-17's email-failed alert). Never the address. */
    private static void warnEmailFailed(OutboxStore.GivenUp row) {
        log.atWarn().addKeyValue("event", "outbox.email_failed").addKeyValue("eventId", row.id())
                .addKeyValue("template", row.destination().substring("email:".length()))
                .addKeyValue("attempts", row.attempts()).log("outbox.email_failed");
    }

    private static Map<UUID, String> refuseAll(List<OutboxRow> rows, RuntimeException e) {
        Map<UUID, String> refused = new HashMap<>();
        rows.forEach(row -> refused.put(row.id(), e.getClass().getSimpleName() + ": " + e.getMessage()));
        return refused;
    }

    /** outbox.publish_failed, at most once per row per minute; never the payload. */
    private void warnRefused(List<OutboxRow> rows, OutboxSender.Result result) {
        long now = System.nanoTime();
        warnedAt.values().removeIf(at -> now - at >= WARN_EVERY_NANOS);
        result.accepted().forEach(warnedAt::remove);
        for (OutboxRow row : rows) {
            String error = result.refused().get(row.id());
            if (error == null || warnedAt.containsKey(row.id())) {
                continue;
            }
            warnedAt.put(row.id(), now);
            log.atWarn().addKeyValue("event", "outbox.publish_failed").addKeyValue("eventId", row.id())
                    .addKeyValue("type", row.type()).addKeyValue("destination", row.destination())
                    .addKeyValue("attempts", row.attempts() + 1).addKeyValue("error", error)
                    .log("outbox.publish_failed");
        }
    }

    /** The database is down (or a statement failed): WARN at most once a minute, then keep trying. */
    private void warnPollFailed(String step, RuntimeException e) {
        long now = System.nanoTime();
        if (now - pollWarnedAt < WARN_EVERY_NANOS) {
            return;
        }
        pollWarnedAt = now;
        log.atWarn().addKeyValue("event", "outbox.poll_failed").addKeyValue("step", step)
                .addKeyValue("error", e.getClass().getSimpleName() + ": " + e.getMessage()).log("outbox.poll_failed");
    }

    @Override
    public void stop() {
        stop(() -> { });
    }

    /** Lets the running batch finish (send and mark), takes no new one, then calls back. */
    @Override
    public void stop(Runnable callback) {
        Thread running = thread;
        stopSignal.countDown();
        if (running == null) {
            callback.run();
            return;
        }
        Thread.ofVirtual().name("outbox-relay-stop").start(() -> {
            try {
                running.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                thread = null;
                callback.run();
            }
        });
    }

    @Override
    public boolean isRunning() {
        Thread running = thread;
        return running != null && running.isAlive() && stopSignal.getCount() > 0;
    }

    /** The highest phase stops first (PLT-04: the relay stops before the web server and the database pool). */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE;
    }
}
