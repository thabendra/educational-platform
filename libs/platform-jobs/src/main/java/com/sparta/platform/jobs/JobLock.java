package com.sparta.platform.jobs;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * One pod at a time per job (PLT-07, §6.3, §8.12): a lease row per job in the service's own
 * {@code job_lock} table (db/jobs/V0_5).
 * <ul>
 *   <li>The lease is taken with one atomic statement; of several pods trying at once exactly one gets
 *       it, the others skip (AC-1). A run already going on this pod also makes the next start skip.</li>
 *   <li>While the job runs, the lease is renewed every {@code renewEvery}, so a job longer than the
 *       lease keeps it (AC-3). If the pod dies, the lease runs out after {@code lease} (AC-2).</li>
 *   <li>At the end the lease is released and the result saved: {@code last_success_at}, or
 *       {@code last_failure_at} and {@code last_error}.</li>
 *   <li>Renew and release touch the row only while this run still holds it (AC-7).</li>
 * </ul>
 * Every time is the database's {@code now()}, never the pod's clock.
 */
public final class JobLock {

    private static final Logger log = LoggerFactory.getLogger(JobLock.class);

    private static final int HOLDER_MAX = 100;   // job_lock.locked_by
    private static final int ERROR_MAX = 500;    // job_lock.last_error

    private static final String TAKE = """
            INSERT INTO job_lock (name, locked_until, locked_by, locked_at)
            VALUES (?, now() + make_interval(secs => ?), ?, now())
            ON CONFLICT (name) DO UPDATE
               SET locked_until = EXCLUDED.locked_until, locked_by = EXCLUDED.locked_by, locked_at = EXCLUDED.locked_at
             WHERE job_lock.locked_until < now()
            RETURNING locked_at""";
    private static final String RENEW = """
            UPDATE job_lock SET locked_until = now() + make_interval(secs => ?)
             WHERE name = ? AND locked_by = ? AND locked_at = ?""";
    private static final String RELEASE_OK = """
            UPDATE job_lock SET locked_until = now(), last_success_at = now()
             WHERE name = ? AND locked_by = ? AND locked_at = ?""";
    private static final String RELEASE_FAILED = """
            UPDATE job_lock SET locked_until = now(), last_failure_at = now(), last_error = ?
             WHERE name = ? AND locked_by = ? AND locked_at = ?""";

    private final JdbcTemplate jdbc;
    private final String holder;
    private final double leaseSeconds;
    private final long renewEveryMillis;
    private volatile boolean stopping;

    /**
     * @param holder     this pod's name (Kubernetes HOSTNAME), saved in {@code locked_by}
     * @param lease      shared.jobs.lease-sec
     * @param renewEvery shared.jobs.renew-every-sec; must be shorter than the lease
     */
    public JobLock(JdbcTemplate jdbc, String holder, Duration lease, Duration renewEvery) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.holder = truncate(Objects.requireNonNull(holder, "holder"), HOLDER_MAX);
        if (lease.isNegative() || lease.isZero() || renewEvery.isNegative() || renewEvery.isZero()
                || renewEvery.compareTo(lease) >= 0) {
            throw new IllegalArgumentException("need 0 < renewEvery < lease, got renewEvery " + renewEvery
                    + " and lease " + lease);
        }
        this.leaseSeconds = lease.toMillis() / 1000.0;
        this.renewEveryMillis = renewEvery.toMillis();
    }

    /**
     * Runs {@code job} if this pod gets the lease (for code that needs one pod at a time outside a schedule,
     * such as the resync of PLT-06).
     *
     * @return true if it ran here, false if another run holds the lease (or the pod is stopping)
     * @throws RuntimeException what the job threw, after the failure is saved and the lease released;
     *         or a {@link DataAccessException} if the lease could not be read (database down)
     */
    public boolean tryRun(String name, Runnable job) {
        Objects.requireNonNull(job, "job");
        return tryRunWithContext(name, context -> job.run());
    }

    /** {@link #tryRun(String, Runnable)} for a job that checks {@link JobContext#shouldStop()} between batches. */
    public boolean tryRunWithContext(String name, Consumer<JobContext> job) {
        Objects.requireNonNull(job, "job");
        JobRun run = take(name);
        if (run == null) {
            return false;
        }
        runHeld(run, job);
        return true;
    }

    /**
     * Takes the lease now, in the caller's thread, and if it got it, hands the run to {@code starter}
     * (for example a new thread). The manual run of the jobs endpoint uses this: it answers 202 only when
     * the lease is really held, and the job runs after the reply (PLT-07 AC-9).
     *
     * @param starter starts the given run; it renews and releases the lease like {@link #tryRunWithContext}
     *                and throws what the job threw
     * @return true if the lease was taken and the run handed over, false if another run holds it
     * @throws DataAccessException if the lease could not be read (database down)
     */
    public boolean tryStart(String name, Consumer<JobContext> job, Consumer<Runnable> starter) {
        Objects.requireNonNull(job, "job");
        Objects.requireNonNull(starter, "starter");
        JobRun run = take(name);
        if (run == null) {
            return false;
        }
        try {
            starter.accept(() -> runHeld(run, job));
        } catch (RuntimeException e) {
            release(run, RELEASE_FAILED, truncate("could not start: " + describe(e), ERROR_MAX));
            throw e;
        }
        return true;
    }

    /** The lease for {@code name}, or null if another run holds it or this pod is stopping. */
    private JobRun take(String name) {
        Objects.requireNonNull(name, "name");
        if (stopping) {
            return null;
        }
        List<OffsetDateTime> taken = jdbc.query(TAKE, (rs, i) -> rs.getObject(1, OffsetDateTime.class),
                name, leaseSeconds, holder);
        return taken.isEmpty() ? null : new JobRun(name, holder, taken.getFirst(), () -> stopping);
    }

    /** Runs the job while holding the lease: renew, then release with the result. */
    private void runHeld(JobRun run, Consumer<JobContext> job) {
        String name = run.jobName();
        Thread renewer = Thread.ofVirtual().name("job-renew-" + name).start(() -> renewUntilFinished(run));
        long started = System.nanoTime();
        log.atInfo().addKeyValue("event", "job.started").addKeyValue("job", name).addKeyValue("pod", holder)
                .log("job.started");
        try {
            job.accept(run);
        } catch (RuntimeException | Error e) {
            stopRenewer(run, renewer);
            log.atError().addKeyValue("event", "job.failed").addKeyValue("job", name)
                    .addKeyValue("error", describe(e)).setCause(e).log("job.failed");
            release(run, RELEASE_FAILED, truncate(describe(e), ERROR_MAX));
            throw e;
        }
        stopRenewer(run, renewer);
        release(run, RELEASE_OK, null);
        log.atInfo().addKeyValue("event", "job.finished").addKeyValue("job", name)
                .addKeyValue("rowsDeleted", run.rows())
                .addKeyValue("durationMs", Duration.ofNanos(System.nanoTime() - started).toMillis())
                .log("job.finished");
    }

    /**
     * Shutdown: running jobs see {@link JobContext#shouldStop()} and stop after their current batch;
     * no new run starts on this pod.
     */
    public void stop() {
        stopping = true;
    }

    /** This pod's name, as saved in {@code locked_by}. */
    public String holder() {
        return holder;
    }

    private void renewUntilFinished(JobRun run) {
        try {
            while (!run.awaitFinished(renewEveryMillis)) {
                try {
                    int renewed = jdbc.update(RENEW, leaseSeconds, run.jobName(), run.holder(), run.takenAt());
                    if (renewed == 0) {
                        run.leaseLost();
                        log.atWarn().addKeyValue("event", "job.lease-lost").addKeyValue("job", run.jobName())
                                .log("job.lease-lost");
                        return;
                    }
                } catch (DataAccessException e) {
                    // Try again at the next turn; if the database stays away, the lease runs out by itself.
                    log.atWarn().addKeyValue("event", "job.renew-failed").addKeyValue("job", run.jobName())
                            .addKeyValue("error", describe(e)).log("job.renew-failed");
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Ends the renewer before the release, so no renew can extend the lease after it was released.
     * (It is woken through the run, never interrupted: interrupting a thread inside a JDBC call would
     * close the pooled connection.)
     */
    private static void stopRenewer(JobRun run, Thread renewer) {
        run.finish();
        try {
            renewer.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void release(JobRun run, String sql, String error) {
        try {
            int released = error == null
                    ? jdbc.update(sql, run.jobName(), run.holder(), run.takenAt())
                    : jdbc.update(sql, error, run.jobName(), run.holder(), run.takenAt());
            if (released == 0) {
                // Another run took the lease meanwhile (a long pause here): its row stays as it is,
                // so this run's result is not saved (AC-7).
                log.atWarn().addKeyValue("event", "job.lease-lost").addKeyValue("job", run.jobName())
                        .log("job.lease-lost: result not saved, another run holds the lease");
            }
        } catch (DataAccessException e) {
            // The lease runs out by itself after lease-sec; the next run goes ahead then.
            log.atWarn().addKeyValue("event", "job.release-failed").addKeyValue("job", run.jobName())
                    .addKeyValue("error", describe(e)).log("job.release-failed");
        }
    }

    private static String describe(Throwable e) {
        return e.getMessage() == null ? e.getClass().getName() : e.getClass().getName() + ": " + e.getMessage();
    }

    private static String truncate(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max);
    }
}
