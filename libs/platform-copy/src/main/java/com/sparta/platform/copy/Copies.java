package com.sparta.platform.copy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.jdbc.core.JdbcTemplate;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Writes copy tables (PLT-06, §8.3): only the listeners and the resync job call it; feature code only reads copies.
 *
 * <p>Each call is one version-checked upsert: a row changes only when the new version is higher than the group's
 * version in the copy. So a late, repeated or out-of-order event changes nothing, an update that arrives before the
 * create still creates the row, and the resync can run while events arrive (the newer version always wins). The
 * database decides in one statement, so two pods applying at the same moment can't interleave.
 *
 * <pre>{@code
 * // in an account.renamed handler (@SpartaListener with dedupe = false, PLT-05)
 * copies.apply(userCopy, "user", userId, Map.of("username", ..., "first_name", ..., ...), event.aggregateVersion(),
 *         envelope.occurredAt());
 * }</pre>
 */
public final class Copies {

    /** The status of a copy row whose source is gone: the row stays, so "no longer available" can be shown. */
    public static final String DELETED = "DELETED";

    private final JdbcTemplate jdbc;
    private final CopyMetrics metrics;
    private final Clock clock;
    private final Map<String, String> statements = new ConcurrentHashMap<>();

    public Copies(JdbcTemplate jdbc, MeterRegistry registry, Clock clock) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.metrics = new CopyMetrics(registry);
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Applies an event to a group found by the table's key, and records how far behind the owner it was.
     *
     * @param values     every column of the group (§8.3: an event carries all fields of its group); a value may be null
     * @param version    the source's version of this group, from 1 up
     * @param occurredAt when the change happened at the owner (the event envelope's occurredAt)
     * @return true when the row changed, false when the copy already had this version or a newer one
     */
    public boolean apply(CopyTable table, String group, UUID key, Map<String, ?> values, long version, Instant occurredAt) {
        Objects.requireNonNull(occurredAt, "occurredAt");
        boolean applied = apply(table, group, key, values, version);
        if (applied) {
            metrics.lag(table.name(), Duration.between(occurredAt, clock.instant()));
        }
        return applied;
    }

    /**
     * Applies values to a group found by the table's key, without a lag (the resync job: its rows are not events).
     *
     * @return true when the row changed, false when the copy already had this version or a newer one
     */
    public boolean apply(CopyTable table, String group, UUID key, Map<String, ?> values, long version) {
        CopyGroup copyGroup = rowGroup(table, group);
        Objects.requireNonNull(key, "key");
        checkVersion(table, copyGroup, version);
        List<Object> args = new ArrayList<>(copyGroup.columns().size() + 2);
        args.add(key);
        args.addAll(columnValues(table, copyGroup, values));
        args.add(version);
        String sql = statements.computeIfAbsent(table.name() + "." + group + ".upsert", s -> CopySql.upsert(table, copyGroup));
        return counted(table, group, jdbc.update(sql, args.toArray()));
    }

    /**
     * Applies a delete event: the group's status column becomes {@value #DELETED} with the event's version, and
     * every other column keeps its last value (AC-6); a row that doesn't exist yet is created as DELETED. The row
     * is never removed here; the service's retention spec purges old DELETED rows.
     *
     * @return true when the row changed, false when the copy already had this version or a newer one
     */
    public boolean markDeleted(CopyTable table, String group, UUID key, long version, Instant occurredAt) {
        CopyGroup copyGroup = rowGroup(table, group);
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(occurredAt, "occurredAt");
        checkVersion(table, copyGroup, version);
        String status = table.statusColumn().filter(copyGroup.columns()::contains).orElseThrow(() ->
                new IllegalArgumentException(table.name() + " group '" + group + "' has no status column to mark DELETED"));
        String sql = statements.computeIfAbsent(table.name() + "." + group + ".delete",
                s -> CopySql.markDeleted(table, copyGroup, status));
        boolean applied = counted(table, group, jdbc.update(sql, key, version));
        if (applied) {
            metrics.lag(table.name(), Duration.between(occurredAt, clock.instant()));
        }
        return applied;
    }

    private boolean counted(CopyTable table, String group, int rows) {
        if (rows == 1) {
            metrics.applied(table.name(), group);
            return true;
        }
        metrics.stale(table.name(), group);
        return false;
    }

    private static CopyGroup rowGroup(CopyTable table, String group) {
        CopyGroup copyGroup = table.group(group);
        if (!copyGroup.byRowKey()) {
            throw new IllegalArgumentException(table.name() + " group '" + group + "' is keyed by "
                    + copyGroup.keyedBy().orElseThrow() + ": apply it with applyByColumn");
        }
        return copyGroup;
    }

    /** Version 0 is what a row has for a group that never arrived, so a real version starts at 1. */
    private static void checkVersion(CopyTable table, CopyGroup group, long version) {
        if (version < 1) {
            throw new IllegalArgumentException(table.name() + " group '" + group.name() + "': version " + version
                    + " is not a source version (they start at 1)");
        }
    }

    /** The values in the group's column order; exactly the group's columns, no more and no fewer. */
    private static List<Object> columnValues(CopyTable table, CopyGroup group, Map<String, ?> values) {
        Objects.requireNonNull(values, "values");
        Set<String> missing = new HashSet<>(group.columns());
        missing.removeAll(values.keySet());
        Set<String> extra = new HashSet<>(values.keySet());
        group.columns().forEach(extra::remove);
        if (!missing.isEmpty() || !extra.isEmpty()) {
            throw new IllegalArgumentException(table.name() + " group '" + group.name() + "' needs exactly "
                    + group.columns() + (missing.isEmpty() ? "" : "; missing " + missing)
                    + (extra.isEmpty() ? "" : "; not in the group " + extra));
        }
        List<Object> ordered = new ArrayList<>(group.columns().size());
        group.columns().forEach(c -> ordered.add(values.get(c)));
        return ordered;
    }
}
