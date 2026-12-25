package com.sparta.platform.copy;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A read-only copy of another service's data (PLT-06, §8.3), declared once by the feature spec that owns it:
 *
 * <pre>{@code
 * CopyTable userCopy = CopyTable.builder("user_copy").key("user_id")
 *     .group("user", "version", "username", "first_name", "last_name", "role", "status")
 *     .statusColumn("status")
 *     .build();
 * }</pre>
 *
 * The upsert and the resync job build their SQL from it, so {@link Builder#build()} refuses a declaration that
 * could not work, or that names anything but plain snake_case identifiers, when the service starts rather than
 * at its first event. Copies hold public data only: a column with "email" in its name is refused (NFR-PR-01).
 * {@code updated_at} is not declared; the copy trigger sets it (sparta_copy_set_updated_at).
 */
public final class CopyTable {

    /** What PostgreSQL accepts unquoted, and nothing that could change a statement. */
    private static final Pattern IDENTIFIER = Pattern.compile("[a-z][a-z0-9_]{0,62}");
    private static final String UPDATED_AT = "updated_at";

    private final String name;
    private final String key;
    private final Map<String, CopyGroup> groups;
    private final Optional<String> statusColumn;

    private CopyTable(String name, String key, Map<String, CopyGroup> groups, Optional<String> statusColumn) {
        this.name = name;
        this.key = key;
        this.groups = groups;
        this.statusColumn = statusColumn;
    }

    public static Builder builder(String table) {
        return new Builder(table);
    }

    public String name() {
        return name;
    }

    /** The key column: the owner's id (user_id, video_id, vendor_id). */
    public String key() {
        return key;
    }

    /** The groups in declaration order. */
    public List<CopyGroup> groups() {
        return List.copyOf(groups.values());
    }

    /** The group of that name. */
    public CopyGroup group(String group) {
        CopyGroup found = groups.get(group);
        if (found == null) {
            throw new IllegalArgumentException(name + " has no group '" + group + "' (it has " + groups.keySet() + ")");
        }
        return found;
    }

    /** The status column, when the copy keeps one (a delete sets it to DELETED and keeps the row). */
    public Optional<String> statusColumn() {
        return statusColumn;
    }

    @Override
    public String toString() {
        return "CopyTable[" + name + ", key " + key + ", groups " + groups.keySet() + "]";
    }

    public static final class Builder {

        private final String table;
        private String key;
        private final List<CopyGroup> groups = new ArrayList<>();
        private String statusColumn;

        private Builder(String table) {
            this.table = table;
        }

        public Builder key(String column) {
            this.key = column;
            return this;
        }

        /** A group of the row found by the table's key. */
        public Builder group(String group, String versionColumn, String... columns) {
            groups.add(new CopyGroup(group, versionColumn, Arrays.asList(columns), Optional.empty()));
            return this;
        }

        /** A group that changes every row whose {@code keyedBy} column has the given value; it never creates a row. */
        public Builder groupBy(String group, String versionColumn, String keyedBy, String... columns) {
            groups.add(new CopyGroup(group, versionColumn, Arrays.asList(columns), Optional.of(keyedBy)));
            return this;
        }

        public Builder statusColumn(String column) {
            this.statusColumn = column;
            return this;
        }

        public CopyTable build() {
            identifier("table name", table);
            if (key == null) {
                throw invalid("has no key column");
            }
            identifier("key column", key);
            if (groups.isEmpty()) {
                throw invalid("has no field group");
            }
            Map<String, CopyGroup> byName = new LinkedHashMap<>();
            Set<String> used = new HashSet<>(Set.of(key));   // every column and version column, once
            for (CopyGroup group : groups) {
                identifier("group name", group.name());
                if (byName.putIfAbsent(group.name(), group) != null) {
                    throw invalid("declares the group '" + group.name() + "' twice");
                }
                if (group.columns().isEmpty()) {
                    throw invalid("group '" + group.name() + "' has no column");
                }
                column(group, group.versionColumn(), used);
                for (String column : group.columns()) {
                    column(group, column, used);
                }
            }
            if (groups.stream().noneMatch(CopyGroup::byRowKey)) {
                throw invalid("has no group found by its key " + key + ", so no event could ever create a row");
            }
            for (CopyGroup group : groups) {
                group.keyedBy().ifPresent(column -> keyedBy(group, column, byName));
            }
            if (statusColumn != null && !rowKeyColumn(statusColumn, byName)) {
                throw invalid("status column '" + statusColumn + "' is not a column of a group found by the key");
            }
            return new CopyTable(table, key, Collections.unmodifiableMap(byName), Optional.ofNullable(statusColumn));
        }

        private void column(CopyGroup group, String column, Set<String> used) {
            identifier("column of group '" + group.name() + "'", column);
            if (column.contains("email")) {
                throw invalid("column '" + column + "': copies hold public data only, never email (NFR-PR-01)");
            }
            if (column.equals(UPDATED_AT)) {
                throw invalid("declares updated_at, which the copy trigger sets (sparta_copy_set_updated_at)");
            }
            if (!used.add(column)) {
                throw invalid("uses '" + column + "' twice: the key, each column and each version column belong to one group only");
            }
        }

        private void keyedBy(CopyGroup group, String column, Map<String, CopyGroup> byName) {
            identifier("keyed-by column of group '" + group.name() + "'", column);
            if (!rowKeyColumn(column, byName)) {
                throw invalid("group '" + group.name() + "' is keyed by '" + column
                        + "', which is not a column of a group found by the key");
            }
        }

        private static boolean rowKeyColumn(String column, Map<String, CopyGroup> byName) {
            return byName.values().stream().filter(CopyGroup::byRowKey).anyMatch(g -> g.columns().contains(column));
        }

        private void identifier(String what, String value) {
            if (value == null || !IDENTIFIER.matcher(value).matches()) {
                throw invalid(what + " '" + value + "' is not a plain snake_case identifier");
            }
        }

        private IllegalArgumentException invalid(String problem) {
            return new IllegalArgumentException("copy table " + table + " " + problem);
        }
    }
}
