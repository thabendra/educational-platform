package com.sparta.platform.copy;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import com.sparta.platform.jobs.JobLock;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Makes the resync job of each copy table (PLT-06), runs it at start-up when the table is empty, and on demand
 * ({@link #runNow}, for POST /actuator/resync/{table}). A service
 * declares each job as a bean, so PLT-07's scheduler also runs it weekly:
 *
 * <pre>{@code
 * @Bean
 * ResyncJob userCopyResync(ResyncJobs resyncs, SyncSource accounts) {
 *     return resyncs.create(USER_COPY, accounts);
 * }
 * }</pre>
 *
 * <ul>
 *   <li>Start-up: once the context has started, every job whose table has no row runs once with reason empty, in its
 *       own virtual thread, so start-up is not held up (AC-7). On several pods the lease lets one of them run it;
 *       the others get BUSY and do nothing.</li>
 *   <li>On demand: the lease is taken before the answer, so STARTED and ALREADY_RUNNING are always true (AC-11).</li>
 *   <li>Shutdown: the start-up and on-demand runs are told to stop after their current page (they then release the
 *       lease), and Spring waits for them, like for the scheduler's runs. The weekly runs belong to the scheduler.</li>
 * </ul>
 */
public final class ResyncJobs implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ResyncJobs.class);

    /** What {@link #runNow} did. */
    public enum ManualRun {
        /** This pod took the lease and started the resync. */
        STARTED,
        /** A resync of this table runs already (on any pod), or this pod is stopping; nothing started. */
        ALREADY_RUNNING,
        /** No copy table of that name in this service. */
        UNKNOWN_TABLE
    }

    private final String service;
    private final Copies copies;
    private final JobLock lock;
    private final PlatformTransactionManager transactions;
    private final JdbcTemplate jdbc;
    private final MeterRegistry registry;
    private final CopyProperties settings;
    private final List<ResyncJob> jobs = new CopyOnWriteArrayList<>();
    private final Map<String, Thread> running = new ConcurrentHashMap<>();
    private volatile boolean started;

    /** @param service spring.application.name, the first part of each lease name */
    public ResyncJobs(String service, Copies copies, JobLock lock, PlatformTransactionManager transactions,
            JdbcTemplate jdbc, MeterRegistry registry, CopyProperties settings) {
        if (service == null || service.isBlank()) {
            throw new IllegalStateException("spring.application.name is missing: resync lease names start with it");
        }
        this.service = service;
        this.copies = Objects.requireNonNull(copies, "copies");
        this.lock = Objects.requireNonNull(lock, "lock");
        this.transactions = Objects.requireNonNull(transactions, "transactions");
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /** The resync job of {@code table}, filled from {@code source}; declare it as a bean. One job per table. */
    public ResyncJob create(CopyTable table, SyncSource source) {
        ResyncJob job = new ResyncJob(service, table, source, copies, lock, transactions, jdbc, registry,
                settings.resyncPageSize(), settings.resyncPause(), settings.resyncWeeklyCron());
        synchronized (jobs) {
            if (jobs.stream().anyMatch(j -> j.table().name().equals(table.name()))) {
                throw new IllegalStateException("two resync jobs for the copy table " + table.name());
            }
            jobs.add(job);
        }
        return job;
    }

    /** The jobs made so far, in order. */
    public List<ResyncJob> jobs() {
        return List.copyOf(jobs);
    }

    // --- start: the resync of empty copies, and on demand ----------------------------------------

    @Override
    public void start() {
        started = true;
        for (ResyncJob job : jobs) {
            if (isEmpty(job.table())) {
                try {
                    startInBackground(job, "empty");   // false: another pod resyncs it already
                } catch (DataAccessException e) {
                    warn(job.table(), "could not take the lease: " + e);
                }
            }
        }
    }

    /**
     * Starts the resync of {@code table} now, reason manual, if no resync of it runs on any pod.
     *
     * @param table the copy table's name, for example user_copy; only declared tables are accepted
     * @throws DataAccessException if the lease could not be read (database down)
     */
    public ManualRun runNow(String table) {
        ResyncJob job = jobs.stream().filter(j -> j.table().name().equals(table)).findFirst().orElse(null);
        if (job == null) {
            return ManualRun.UNKNOWN_TABLE;
        }
        return startInBackground(job, "manual") ? ManualRun.STARTED : ManualRun.ALREADY_RUNNING;
    }

    /** Takes the lease here, then runs the resync in its own virtual thread, which shutdown waits for. */
    private boolean startInBackground(ResyncJob job, String reason) {
        return job.start(reason, held -> {
            Thread thread = Thread.ofVirtual().name("resync-" + job.table().name()).unstarted(() -> {
                try {
                    held.run();
                } catch (RuntimeException e) {
                    // Logged by the resync (copy.resync_failed) and saved by the lease (last_error).
                } finally {
                    running.remove(job.name());
                }
            });
            running.put(job.name(), thread);
            thread.start();
        });
    }

    /** True when the copy has no row; false, with a warning, when the database cannot tell (the weekly run repairs). */
    private boolean isEmpty(CopyTable table) {
        try {
            // The table name is a checked identifier (CopyTable), never input.
            return !Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM " + table.name() + ")", Boolean.class));
        } catch (DataAccessException e) {
            warn(table, "could not tell whether the copy is empty: " + e);
            return false;
        }
    }

    private static void warn(CopyTable table, String error) {
        log.atWarn().addKeyValue("event", "copy.resync_failed").addKeyValue("table", table.name())
                .addKeyValue("page", 0).addKeyValue("applied", 0).addKeyValue("error", error)
                .log("copy.resync_failed");
    }

    // --- stop ----------------------------------------------------------------------------------

    @Override
    public void stop() {
        stop(() -> { });
    }

    /** Tells the start-up runs to stop after their page, and calls {@code callback} once they ended. */
    @Override
    public void stop(Runnable callback) {
        started = false;
        lock.stop();
        List<Thread> stillRunning = List.copyOf(running.values());
        Thread.ofVirtual().name("resync-stop").start(() -> {
            for (Thread t : stillRunning) {
                try {
                    t.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            callback.run();
        });
    }

    @Override
    public boolean isRunning() {
        return started;
    }

    /** Stops with the scheduler, before the web server and long before the data source closes. */
    @Override
    public int getPhase() {
        return SmartLifecycle.DEFAULT_PHASE;
    }

    /** For tests: how many start-up and on-demand runs are going on now. */
    int runningNow() {
        return running.size();
    }
}
