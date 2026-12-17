package com.sparta.platform.jobs;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a scheduled job (PLT-07). {@link JobScheduler} finds every bean method with this annotation at
 * start-up and, at each cron time (read in UTC), waits a random start offset, then runs the method on one
 * pod only, through {@link JobLock}. Runs are counted in the job metrics.
 *
 * <p>The method returns void and takes no argument, or one {@link JobContext} (a long job checks
 * {@link JobContext#shouldStop()} between batches). Any other shape stops start-up.
 *
 * <p>Like every job, it must be safe to run late, twice or after a crash: it works from the data
 * ("rows older than 90 days"), never from what the last run did (§8.12).
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface SpartaJob {

    /** The job's name in job_lock: service, dot, lowercase words with hyphens (notification.purge-notices). */
    String name();

    /**
     * Six-field cron (second minute hour day month weekday), read in UTC. Placeholders are resolved,
     * for example {@code ${sparta.notification.purge.cron:${sparta.purge.daily-cron}}}.
     */
    String cron();
}
