package com.sparta.platform.jobs;

import java.time.Duration;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs a purge in batches (PLT-07, §8.12):
 * <ul>
 *   <li>each batch deletes at most {@code batchSize} rows in its own transaction, so locks are short
 *       and earlier batches stay deleted if a later one fails (AC-4, AC-5, AC-6);</li>
 *   <li>each batch runs with the job statement timeout (PLT-01), set with SET LOCAL so it ends with the
 *       transaction;</li>
 *   <li>a short pause between batches lets normal writes through;</li>
 *   <li>it stops when a batch deletes fewer than {@code batchSize} rows and no old rows are left (a row
 *       updated while its batch ran moved to a new ctid and was missed; the next batch takes it), when a
 *       batch deletes nothing at all, after
 *       {@code maxRun} (the rest waits for the next run), or when the job is told to stop: after the current
 *       batch has committed (AC-12).</li>
 * </ul>
 * A failing batch rolls back and its exception is thrown on; JobLock saves it as the run's failure.
 */
public final class PurgeRunner {

    private static final Logger log = LoggerFactory.getLogger(PurgeRunner.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final int batchSize;
    private final long pauseMillis;
    private final Duration maxRun;
    private final String statementTimeoutMs;

    /**
     * @param batchSize        shared.purge.batch-size
     * @param pause            shared.purge.pause-ms
     * @param maxRun           shared.purge.max-run-minutes
     * @param statementTimeout shared.service.job-statement-timeout-ms
     */
    public PurgeRunner(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, int batchSize,
            Duration pause, Duration maxRun, Duration statementTimeout) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
        if (batchSize <= 0 || pause.isNegative() || maxRun.isNegative() || maxRun.isZero()
                || statementTimeout.isNegative() || statementTimeout.isZero()) {
            throw new IllegalArgumentException("need batchSize > 0, pause >= 0, maxRun > 0, statementTimeout > 0");
        }
        this.batchSize = batchSize;
        this.pauseMillis = pause.toMillis();
        this.maxRun = maxRun;
        this.statementTimeoutMs = Long.toString(statementTimeout.toMillis());
    }

    /**
     * Deletes the purge's old rows in batches, reporting each batch to {@code context}.
     *
     * @return the rows deleted in this run
     */
    public long run(PurgeRegistration purge, JobContext context) {
        String sql = PurgeJob.deleteBatchSql(purge);
        String leftSql = PurgeJob.oldRowsLeftSql(purge);
        double retentionSeconds = purge.retention().toSeconds();
        long deadline = System.nanoTime() + maxRun.toNanos();
        long total = 0;
        while (true) {
            int deleted = deleteOneBatch(sql, retentionSeconds);
            total += deleted;
            context.reportProgress(deleted);
            // A batch of 0 ends the run even if old rows are left (ones it can't delete now): no busy loop.
            if (context.shouldStop() || deleted == 0
                    || (deleted < batchSize && !oldRowsLeft(leftSql, retentionSeconds))) {
                return total;
            }
            if (System.nanoTime() >= deadline) {
                log.atInfo().addKeyValue("event", "purge.time-limit").addKeyValue("job", purge.name())
                        .addKeyValue("rowsDeleted", total).log("purge.time-limit: the rest waits for the next run");
                return total;
            }
            if (!pause()) {
                return total;
            }
        }
    }

    private int deleteOneBatch(String sql, double retentionSeconds) {
        Integer deleted = transactions.execute(status -> {
            // set_config(..., true) is SET LOCAL: the job timeout ends with this transaction.
            jdbc.queryForObject("SELECT set_config('statement_timeout', ?, true)", String.class, statementTimeoutMs);
            return jdbc.update(sql, retentionSeconds, batchSize);
        });
        return deleted == null ? 0 : deleted;
    }

    private boolean oldRowsLeft(String sql, double retentionSeconds) {
        return Boolean.TRUE.equals(jdbc.queryForObject(sql, Boolean.class, retentionSeconds));
    }

    /** False if the thread was interrupted: stop after the batch that is already committed. */
    private boolean pause() {
        if (pauseMillis == 0) {
            return true;
        }
        try {
            Thread.sleep(pauseMillis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
