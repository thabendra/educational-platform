package com.sparta.platform.jobs;

/**
 * A job whose name and cron are known only at run time, declared as a Spring bean; {@link JobScheduler} schedules it
 * like a {@link SpartaJob} method. For jobs a library makes per declaration, such as the resync job of each copy
 * table (PLT-06: one per table, named {@code <service>.resync-<table>}, at shared.copy.resync-weekly-cron).
 *
 * <p>The scheduler holds the job's lease while {@link #run} runs, so the job must not take it again.
 */
public interface ScheduledJob {

    /** The job name, as in job_lock: service, dot, lowercase words with hyphens. */
    String name();

    /** Its cron (UTC, Spring's six fields), already resolved. */
    String cron();

    /** One run, while the scheduler holds the lease; checks {@link JobContext#shouldStop()} between batches. */
    void run(JobContext context);
}
