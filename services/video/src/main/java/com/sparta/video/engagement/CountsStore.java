package com.sparta.video.engagement;

import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * A video's like count from Engagement's totals (VID-19, §5.13, §8.8, D181 a): one conditional UPDATE, so only a newer
 * version writes and a DELETED or unknown video changes nothing (no row is made). videos isn't a copy table, so this
 * is not {@code Copies}; it is counted in the same {@code copy_apply_total{table=videos, group=likes, result}} the
 * copy library uses for vendor_copy.
 */
@Repository
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class CountsStore {

    static final String METRIC = "copy.apply";

    private final JdbcTemplate sql;
    private final MeterRegistry meters;

    public CountsStore(JdbcTemplate sql, MeterRegistry meters) {
        this.sql = sql;
        this.meters = meters;
    }

    /** True when the total was newer and written; version raised too, as every videos update (PLT-03). */
    public boolean likes(UUID videoId, long likes, long version) {
        boolean applied = sql.update("UPDATE videos SET like_count = ?, likes_version = ?, version = version + 1"
                + " WHERE id = ? AND likes_version < ? AND status <> 'DELETED'", likes, version, videoId, version) == 1;
        meters.counter(METRIC, "table", "videos", "group", "likes", "result", applied ? "applied" : "stale")
                .increment();
        return applied;
    }
}
