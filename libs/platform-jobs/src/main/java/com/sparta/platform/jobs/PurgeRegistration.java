package com.sparta.platform.jobs;

import java.time.Duration;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * One purge (PLT-07, §8.12): delete the rows of {@code table} whose {@code timeColumn} is older than
 * {@code retention}, and that also match {@code extraCondition} if one is given.
 * Made with {@link PurgeJob#register}; a service declares it as a Spring bean.
 *
 * <p>Table and column names go into the SQL text, so they are checked here: plain lowercase names only.
 * A wrong name stops start-up, never a 02:00 run. {@code extraCondition} is fixed SQL from the spec
 * (for example {@code published_at IS NOT NULL}), never user input.
 *
 * @param name           the job name, as in job_lock (for example {@code notification.purge-notices})
 * @param table          the table to delete from
 * @param timeColumn     the time column; it must have an index that starts with it (PurgeChecks.assertIndexed)
 * @param retention      how long rows are kept
 * @param extraCondition fixed SQL that rows must also match to be deleted, or "" for none
 */
public record PurgeRegistration(String name, String table, String timeColumn, Duration retention,
        String extraCondition) {

    /** Same rule as job_lock_name_ck: service, dot, lowercase words with hyphens. */
    private static final Pattern JOB_NAME = Pattern.compile("^[a-z]+\\.[a-z0-9-]+$");
    private static final int JOB_NAME_MAX = 80;
    private static final Pattern SQL_NAME = Pattern.compile("^[a-z_][a-z0-9_]*$");

    public PurgeRegistration {
        Objects.requireNonNull(name, "name");
        if (name.length() > JOB_NAME_MAX || !JOB_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("job name must look like 'service.lowercase-words': " + name);
        }
        requireSqlName("table", table);
        requireSqlName("timeColumn", timeColumn);
        Objects.requireNonNull(retention, "retention");
        if (retention.isNegative() || retention.isZero()) {
            throw new IllegalArgumentException("retention must be positive: " + retention);
        }
        extraCondition = extraCondition == null ? "" : extraCondition.strip();
        if (extraCondition.contains(";")) {
            throw new IllegalArgumentException("extraCondition must be one condition, no ';': " + extraCondition);
        }
    }

    private static void requireSqlName(String what, String value) {
        Objects.requireNonNull(value, what);
        if (!SQL_NAME.matcher(value).matches()) {
            throw new IllegalArgumentException(what + " must be a plain lowercase SQL name: " + value);
        }
    }
}
