package com.sparta.platform.jobs;

/**
 * What a running job sees (PLT-07). A job checks {@link #shouldStop()} between batches and stops there:
 * the pod is shutting down, or another pod has taken the lease after this one lost it.
 */
public interface JobContext {

    /** The job's name, for example {@code notification.purge-notices}. */
    String jobName();

    /** True when the job must stop after its current batch. */
    boolean shouldStop();

    /** Adds {@code rows} to the rows this run has done (deleted, for a purge); shown in job.finished. */
    void reportProgress(long rows);
}
