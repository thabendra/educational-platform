package com.sparta.platform.jobs;

import java.time.Duration;

/**
 * Plain purges (PLT-07, §8.12): one daily job per table that deletes old rows in batches.
 *
 * A service declares each purge as a Spring bean (a method annotated with Bean):
 * <pre>{@code
 * PurgeRegistration purgeNotices() {
 *     return PurgeJob.register("notification.purge-notices", "notices", "created_at", Duration.ofDays(90), "");
 * }
 * }</pre>
 * The library schedules every registered purge at shared.purge.daily-cron and runs it with
 * {@link PurgeRunner}.
 */
public final class PurgeJob {

    private PurgeJob() {
    }

    /**
     * Describes a purge. Nothing runs here; the names are checked (see {@link PurgeRegistration}).
     *
     * @param extraCondition fixed SQL from the spec, never user input; "" for none
     */
    public static PurgeRegistration register(String name, String table, String timeColumn, Duration retention,
            String extraCondition) {
        return new PurgeRegistration(name, table, timeColumn, retention, extraCondition);
    }

    /**
     * The SQL of one batch. Parameters: 1 = retention in seconds, 2 = batch size.
     * PostgreSQL has no DELETE ... LIMIT, so the inner SELECT picks the batch: the oldest rows first, found
     * through the time column's index, and ctid (the row's physical address) points at exactly those rows.
     * The extra condition is put in brackets, so an OR inside it cannot widen the delete.
     */
    public static String deleteBatchSql(PurgeRegistration purge) {
        String extra = purge.extraCondition().isEmpty() ? "" : " AND (" + purge.extraCondition() + ")";
        return "DELETE FROM " + purge.table() + " WHERE ctid IN ("
                + "SELECT ctid FROM " + purge.table()
                + " WHERE " + purge.timeColumn() + " < now() - make_interval(secs => ?)" + extra
                + " ORDER BY " + purge.timeColumn() + " LIMIT ?)";
    }
}
