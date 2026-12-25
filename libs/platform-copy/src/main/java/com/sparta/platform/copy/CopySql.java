package com.sparta.platform.copy;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * The statements of a copy table, built from its declaration. Every name in them passed CopyTable's identifier
 * check, so they can be put into the SQL as they are; values are always parameters.
 */
final class CopySql {

    private CopySql() {
    }

    /**
     * The version-checked upsert of a group found by the table's key (§8.3). Parameters: the key, the group's
     * columns in declaration order, the version. One row changed: applied; none: the copy had this or a newer
     * version. A row that doesn't exist yet is created with only this group set (the other groups' columns NULL,
     * their versions 0), so an update that comes before the create, or one group before another, still works.
     */
    static String upsert(CopyTable table, CopyGroup group) {
        List<String> columns = new ArrayList<>();
        columns.add(table.key());
        columns.addAll(group.columns());
        columns.add(group.versionColumn());
        return insertOrNewer(table, group, columns);
    }

    /**
     * The delete of a group found by the table's key: its status column set to DELETED and its version, every
     * other column as it was (AC-6). A row that doesn't exist yet is created as DELETED. Parameters: the key, the
     * version.
     */
    static String markDeleted(CopyTable table, CopyGroup group, String statusColumn) {
        String version = group.versionColumn();
        return "INSERT INTO " + table.name() + " (" + table.key() + ", " + statusColumn + ", " + version + ")"
                + " VALUES (?, '" + Copies.DELETED + "', ?)"
                + " ON CONFLICT (" + table.key() + ") DO UPDATE SET "
                + statusColumn + " = EXCLUDED." + statusColumn + ", " + version + " = EXCLUDED." + version
                + " WHERE " + table.name() + "." + version + " < EXCLUDED." + version;
    }

    /**
     * The version-checked update of a group keyed by another column (video_copy's channel by vendor_id): every row
     * with that value whose group version is older. It never inserts: a channel name alone makes no video row.
     * Parameters: the group's columns in declaration order, the version, the column's value, the version again.
     */
    static String updateWhere(CopyTable table, CopyGroup group, String column) {
        String version = group.versionColumn();
        String set = group.columns().stream().map(c -> c + " = ?").collect(Collectors.joining(", "));
        return "UPDATE " + table.name() + " SET " + set + ", " + version + " = ?"
                + " WHERE " + column + " = ? AND " + version + " < ?";
    }

    private static String insertOrNewer(CopyTable table, CopyGroup group, List<String> columns) {
        String version = group.versionColumn();
        String set = columns.stream().skip(1)   // never the key
                .map(c -> c + " = EXCLUDED." + c)
                .collect(Collectors.joining(", "));
        return "INSERT INTO " + table.name() + " (" + String.join(", ", columns) + ")"
                + " VALUES (" + String.join(", ", columns.stream().map(c -> "?").toList()) + ")"
                + " ON CONFLICT (" + table.key() + ") DO UPDATE SET " + set
                + " WHERE " + table.name() + "." + version + " < EXCLUDED." + version;
    }
}
