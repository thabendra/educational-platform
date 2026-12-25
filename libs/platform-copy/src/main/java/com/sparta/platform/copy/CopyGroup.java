package com.sparta.platform.copy;

import java.util.List;
import java.util.Optional;

/**
 * A field group of a copy table (§8.3): columns from one source that change together, with their own version
 * column. An event or a sync item always carries every column of its group, so one of them can build the group.
 *
 * <p>Most groups belong to one row, found by the table's key. A group {@linkplain #keyedBy() keyed by another
 * column} changes every row with that value instead and never creates a row: video_copy's channel group is keyed
 * by vendor_id, so a channel rename reaches all of that vendor's videos.
 *
 * @param name          the group's name, as handlers and sync sources refer to it ("user", "channel")
 * @param versionColumn its version column: {@code version} for the main group, otherwise {@code <group>_version}
 * @param columns       the columns it sets, in declaration order
 * @param keyedBy       the column that finds its rows when it is not the table's key
 */
public record CopyGroup(String name, String versionColumn, List<String> columns, Optional<String> keyedBy) {

    public CopyGroup {
        columns = List.copyOf(columns);
    }

    /** True when the group is found by the table's key, so applying it can create the row. */
    public boolean byRowKey() {
        return keyedBy.isEmpty();
    }
}
