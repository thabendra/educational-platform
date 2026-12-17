package com.sparta.platform.jobs.testing;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.springframework.jdbc.core.JdbcTemplate;

import com.sparta.platform.jobs.JobContext;
import com.sparta.platform.jobs.PurgeRegistration;
import com.sparta.platform.jobs.PurgeRunner;

/**
 * Checks every service runs on its own purges, in its own tests, on its migrated PostgreSQL (PLT-07):
 * <ul>
 *   <li>{@link #assertIndexed}: the time column has an index that starts with it, so a batch never scans
 *       the whole table (AC-11, purge_registry_rule);</li>
 *   <li>{@link #assertNewerRowsStay}: a run deletes old rows and keeps every row newer than the retention
 *       (threat "a purge deletes the wrong rows").</li>
 * </ul>
 * Call both for each PurgeRegistration bean of the service, so a new purge is checked without a new test.
 */
public final class PurgeChecks {

    /** An index on the table whose first column is the time column (partial indexes count too). */
    private static final String INDEX_ON_TIME_COLUMN = """
            SELECT count(*)
              FROM pg_index i
              JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0]
             WHERE i.indrelid = to_regclass(?) AND a.attname = ?""";

    private PurgeChecks() {
    }

    /** Fails if no index of the purge's table starts with its time column. */
    public static void assertIndexed(JdbcTemplate jdbc, PurgeRegistration purge) {
        Long indexes = jdbc.queryForObject(INDEX_ON_TIME_COLUMN, Long.class, purge.table(), purge.timeColumn());
        if (indexes == null || indexes == 0) {
            throw new AssertionError("purge " + purge.name() + ": table " + purge.table()
                    + " has no index that starts with " + purge.timeColumn()
                    + "; each batch would read the whole table. Add one in a migration.");
        }
    }

    /**
     * Inserts one row just older and one just newer than the retention (through {@code insertRowAt}, which
     * writes a valid row of the table with the given age in its time column), runs the purge, and fails if a
     * row newer than the retention is gone, or if nothing old was deleted.
     *
     * <p>{@code insertRowAt} must write a row that also matches the purge's extra condition, if it has one.
     */
    public static void assertNewerRowsStay(JdbcTemplate jdbc, PurgeRunner runner, PurgeRegistration purge,
            Consumer<Duration> insertRowAt) {
        Duration oneHour = Duration.ofHours(1);
        insertRowAt.accept(purge.retention().plus(oneHour));
        insertRowAt.accept(purge.retention().minus(oneHour));
        String countNewer = "SELECT count(*) FROM " + purge.table() + " WHERE " + purge.timeColumn()
                + " >= now() - make_interval(secs => ?)";
        double retentionSeconds = purge.retention().toSeconds();
        Long newerBefore = jdbc.queryForObject(countNewer, Long.class, retentionSeconds);

        long deleted = runner.run(purge, new CountingContext(purge.name()));

        Long newerAfter = jdbc.queryForObject(countNewer, Long.class, retentionSeconds);
        if (newerAfter == null || !newerAfter.equals(newerBefore)) {
            throw new AssertionError("purge " + purge.name() + " deleted rows newer than the retention: "
                    + newerBefore + " before, " + newerAfter + " after");
        }
        if (deleted == 0) {
            throw new AssertionError("purge " + purge.name() + " deleted nothing; the old row is still there");
        }
    }

    /** A JobContext for running a purge directly in a test. */
    private static final class CountingContext implements JobContext {
        private final String name;
        private final AtomicLong rows = new AtomicLong();

        CountingContext(String name) {
            this.name = name;
        }

        @Override
        public String jobName() {
            return name;
        }

        @Override
        public boolean shouldStop() {
            return false;
        }

        @Override
        public void reportProgress(long rows) {
            this.rows.addAndGet(rows);
        }
    }
}
