package com.sparta.platform.copy;

import java.time.Duration;
import java.util.Objects;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.sparta.platform.jobs.JobContext;
import com.sparta.platform.jobs.JobLock;
import com.sparta.platform.jobs.ScheduledJob;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Fills or repairs one copy table from its owner (PLT-06, §7.1): pages through the owner's sync call and applies
 * every row with the same version-checked writes as the events, so it can run while events arrive and never
 * overwrites a newer event (AC-8). It never deletes a copy row the owner no longer returns; deletions only come
 * through events.
 *
 * <ul>
 *   <li>One pod at a time: the PLT-07 job lease {@code <service>.resync-<table with - for _>} (AC-9), for example
 *       engagement.resync-user-copy.</li>
 *   <li>One transaction per page, then a pause (shared.copy.resync-pause-ms), so the owner and the copy are never
 *       busy for long.</li>
 *   <li>When the owner fails (after the retries of its client policy) the run stops: the pages before stay applied,
 *       copy.resync_failed is logged, the lease records the failure, and the next run starts again from the first
 *       page (AC-10; safe, because applying is idempotent).</li>
 * </ul>
 * As a Spring bean it is also a {@link ScheduledJob}: PLT-07's scheduler runs it weekly (shared.copy.resync-weekly-cron)
 * on one pod, and lists it in /actuator/jobs.
 */
public final class ResyncJob implements ScheduledJob {

    private static final Logger log = LoggerFactory.getLogger(ResyncJob.class);
    static final int MAX_PAGE_SIZE = 1000;   // sync_paging_rules

    /** What a call to {@link #run} did. */
    public enum Outcome {
        /** It ran here and read every page. */
        FINISHED,
        /** Another pod (or run) holds the lease, so nothing ran here. */
        BUSY,
        /** It stopped: the owner or the database failed, or the pod is stopping. */
        FAILED
    }

    private final CopyTable table;
    private final String jobName;
    private final SyncSource source;
    private final Copies copies;
    private final JobLock lock;
    private final TransactionTemplate transaction;
    private final CopyMetrics metrics;
    private final int pageSize;
    private final Duration pause;
    private final String weeklyCron;

    /**
     * @param service  the service's name, the first part of the lease name (engagement)
     * @param pageSize shared.copy.resync-page-size, 1 to 1000
     * @param pause    shared.copy.resync-pause-ms, between two pages
     * @param weeklyCron shared.copy.resync-weekly-cron (UTC), the scheduler's repair run
     */
    public ResyncJob(String service, CopyTable table, SyncSource source, Copies copies, JobLock lock,
            PlatformTransactionManager transactions, JdbcTemplate jdbc, MeterRegistry registry, int pageSize,
            Duration pause, String weeklyCron) {
        this.table = Objects.requireNonNull(table, "table");
        this.jobName = Objects.requireNonNull(service, "service") + ".resync-" + table.name().replace('_', '-');
        this.source = Objects.requireNonNull(source, "source");
        this.copies = Objects.requireNonNull(copies, "copies");
        this.lock = Objects.requireNonNull(lock, "lock");
        this.transaction = new TransactionTemplate(transactions);
        if (pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("resync page size " + pageSize + " is not 1 to " + MAX_PAGE_SIZE);
        }
        this.pageSize = pageSize;
        this.pause = Objects.requireNonNull(pause, "pause");
        if (pause.isNegative()) {
            throw new IllegalArgumentException("resync pause " + pause + " is negative");
        }
        this.weeklyCron = Objects.requireNonNull(weeklyCron, "weeklyCron");
        this.metrics = new CopyMetrics(registry);
        metrics.registerResync(table.name(), jobName, Objects.requireNonNull(jdbc, "jdbc"));
    }

    public CopyTable table() {
        return table;
    }

    /** The lease's name, for example engagement.resync-user-copy. */
    public String jobName() {
        return jobName;
    }

    /** The job's name for the scheduler: the lease's name. */
    @Override
    public String name() {
        return jobName;
    }

    @Override
    public String cron() {
        return weeklyCron;
    }

    /** The weekly run, while the scheduler holds the lease; throws when it fails, so the run counts failed. */
    @Override
    public void run(JobContext context) {
        resync(context, "weekly");
    }

    /**
     * Runs the resync here if this pod gets the lease, and returns when it is done.
     *
     * @param reason why it runs (empty, weekly or manual), for the logs
     */
    public Outcome run(String reason) {
        try {
            return lock.tryRunWithContext(jobName, context -> resync(context, reason)) ? Outcome.FINISHED : Outcome.BUSY;
        } catch (RuntimeException e) {
            return Outcome.FAILED;   // logged in resync (or by the lease, when the database was down at the start)
        }
    }

    /**
     * Takes the lease now, in the caller's thread, and if it got it hands the run to {@code starter} (a new thread):
     * the manual run answers 202 only when the lease is really held, and 409 otherwise (AC-11).
     *
     * @param starter starts the given run; the run throws what the resync threw, after the lease recorded it
     * @return false if another run (on any pod) holds the lease, or this pod is stopping
     * @throws org.springframework.dao.DataAccessException if the lease could not be read (database down)
     */
    public boolean start(String reason, Consumer<Runnable> starter) {
        return lock.tryStart(jobName, context -> resync(context, reason), starter);
    }

    private void resync(JobContext context, String reason) {
        log.atInfo().addKeyValue("event", "copy.resync_started").addKeyValue("table", table.name())
                .addKeyValue("reason", reason).log("copy.resync_started");
        long started = System.nanoTime();
        Totals totals = new Totals();
        String afterId = "";
        int page = 0;
        while (true) {
            page++;
            SyncPage rows;
            try {
                rows = source.page(afterId, pageSize);
                long applied = Objects.requireNonNull(transaction.execute(status -> apply(rows)));
                long read = rows.rows().size();
                totals.read += read;
                totals.applied += applied;
                metrics.resyncRows(table.name(), applied, read - applied);
                if (!rows.last() && rows.nextAfterId().equals(afterId)) {
                    throw new IllegalStateException("the owner answered after_id '" + afterId
                            + "' with the same next_after_id, so the resync would never end");
                }
            } catch (RuntimeException e) {
                failed(page, totals, e.toString());
                throw e;
            }
            context.reportProgress(rows.rows().size());
            if (rows.last()) {
                break;
            }
            afterId = rows.nextAfterId();
            if (context.shouldStop() || !pause()) {
                failed(page, totals, "stopped: the pod is stopping or another pod took the lease");
                throw new IllegalStateException("resync of " + table.name() + " stopped after page " + page);
            }
        }
        log.atInfo().addKeyValue("event", "copy.resync_finished").addKeyValue("table", table.name())
                .addKeyValue("read", totals.read).addKeyValue("applied", totals.applied)
                .addKeyValue("stale", totals.read - totals.applied)
                .addKeyValue("durationMs", Duration.ofNanos(System.nanoTime() - started).toMillis())
                .log("copy.resync_finished");
    }

    /** One page, in the caller's transaction (counted by the caller once it is committed); the rows it changed. */
    private long apply(SyncPage page) {
        long applied = 0;
        for (SyncPage.Row row : page.rows()) {
            if (copies.write(table, row)) {
                applied++;
            }
        }
        return applied;
    }

    /** False when the thread was interrupted while it waited. */
    private boolean pause() {
        if (pause.isZero()) {
            return true;
        }
        try {
            Thread.sleep(pause);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void failed(int page, Totals totals, String error) {
        log.atWarn().addKeyValue("event", "copy.resync_failed").addKeyValue("table", table.name())
                .addKeyValue("page", page).addKeyValue("applied", totals.applied).addKeyValue("error", error)
                .log("copy.resync_failed");
    }

    private static final class Totals {
        long read;
        long applied;
    }
}
