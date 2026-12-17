package com.sparta.platform.jobs;

import java.time.OffsetDateTime;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * One run of a job on this pod, while it holds the lease. The lease is known by its holder and the
 * moment it was taken ({@code locked_by}, {@code locked_at}): renew and release touch the row only
 * while both still match, so a run that lost its lease can never change the new holder's row (AC-7).
 */
final class JobRun implements JobContext {

    private final String name;
    private final String holder;
    private final OffsetDateTime takenAt;
    private final BooleanSupplier stopping;
    private final AtomicLong rows = new AtomicLong();
    private final CountDownLatch finished = new CountDownLatch(1);
    private volatile boolean leaseLost;

    JobRun(String name, String holder, OffsetDateTime takenAt, BooleanSupplier stopping) {
        this.name = name;
        this.holder = holder;
        this.takenAt = takenAt;
        this.stopping = stopping;
    }

    @Override
    public String jobName() {
        return name;
    }

    @Override
    public boolean shouldStop() {
        return leaseLost || stopping.getAsBoolean();
    }

    @Override
    public void reportProgress(long rows) {
        this.rows.addAndGet(rows);
    }

    long rows() {
        return rows.get();
    }

    String holder() {
        return holder;
    }

    OffsetDateTime takenAt() {
        return takenAt;
    }

    void leaseLost() {
        leaseLost = true;
    }

    void finish() {
        finished.countDown();
    }

    /** The renewer's wait: true once the run is finished, false when {@code millis} passed first. */
    boolean awaitFinished(long millis) throws InterruptedException {
        return finished.await(millis, TimeUnit.MILLISECONDS);
    }
}
