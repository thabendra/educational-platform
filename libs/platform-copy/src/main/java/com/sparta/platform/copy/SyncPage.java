package com.sparta.platform.copy;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * One page from the owner's sync call, as the copy's writes. An owner row can give more than one write: a video sync
 * item sets video_copy's video group and its channel group.
 *
 * @param rows        the writes, in the owner's order
 * @param nextAfterId the last id of the page, or empty when it was the last page
 */
public record SyncPage(List<Row> rows, String nextAfterId) {

    public SyncPage {
        rows = List.copyOf(rows);
        Objects.requireNonNull(nextAfterId, "nextAfterId (empty on the last page)");
    }

    /** True when there is no page after this one. */
    public boolean last() {
        return nextAfterId.isEmpty();
    }

    /**
     * One write of a group, with the owner's version of it (the same version its events carry).
     *
     * @param values every column of the group, as for an event
     */
    public record Row(String group, UUID key, Map<String, ?> values, long version) {

        public Row {
            Objects.requireNonNull(group, "group");
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(values, "values");
        }
    }
}
