package com.sparta.video.home;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * Channels as Video's copy has them (VID-15, FR-HF-04, FR-HF-05, FR-SB-01): only shown vendors (ACTIVE or SUSPENDED;
 * a removed one is gone, a suspended one stays, D170 a). The name search uses vendor_copy_channel_name_trgm_idx.
 */
@Repository
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class ChannelStore {

    /** A vendor's counts for the Super Admin's Vendors page (VID-21). */
    public record Stats(long videos, long subscribers) {
        public static final Stats NONE = new Stats(0, 0);
    }

    /** The Vendors page's limit on the database (VID-21 resilience, as VID-20's D185 a). */
    static final String STATS_TIMEOUT = "500ms";

    /** A channel; {@code availableVideos} is only counted for {@link #byIds}. */
    public record ChannelRow(UUID id, String name, long subscribers, int availableVideos) {
    }

    private static final String SHOWN = FeedStore.SHOWN;

    private final JdbcTemplate sql;

    public ChannelStore(JdbcTemplate sql) {
        this.sql = sql;
    }

    /** Up to {@code max} shown channels whose name contains {@code like}, closest to {@code text} first. */
    public List<ChannelRow> search(String like, String text, int max) {
        return sql.query("SELECT vendor_id, coalesce(channel_name, '') AS name, subscribers, 0 AS videos"
                + " FROM vendor_copy WHERE status IN " + SHOWN + " AND lower(channel_name) LIKE ?"
                + " ORDER BY similarity(lower(channel_name), ?) DESC, vendor_id LIMIT ?", ChannelStore::row, like,
                text, max);
    }

    /** The shown channel {@code id}; empty for an unknown, removed or not yet active one. */
    public Optional<ChannelRow> channel(UUID id) {
        return sql.query("SELECT vendor_id, coalesce(channel_name, '') AS name, subscribers, 0 AS videos"
                + " FROM vendor_copy WHERE vendor_id = ? AND status IN " + SHOWN, ChannelStore::row, id).stream()
                .findFirst();
    }

    /**
     * The counts of {@code ids} in one query (VID-21, CR-08, D187 a): AVAILABLE + PREPARING videos, and the copy's
     * subscribers (VID-19). Every vendor, removed ones too; one that Video doesn't know is left out (the caller fills
     * in zeros). At most {@value #STATS_TIMEOUT} in the database: slower is answered UNAVAILABLE.
     */
    @Transactional(readOnly = true)
    public Map<UUID, Stats> stats(List<UUID> ids) {
        Map<UUID, Stats> found = new HashMap<>();
        if (ids.isEmpty()) {
            return found;
        }
        String array = ids.stream().map(UUID::toString).collect(Collectors.joining(",", "{", "}"));
        sql.execute("SET LOCAL statement_timeout = '" + STATS_TIMEOUT + "'");
        sql.query("SELECT ids.id, coalesce(v.n, 0) AS videos, coalesce(c.subscribers, 0) AS subscribers"
                + " FROM unnest(?::uuid[]) AS ids (id) LEFT JOIN vendor_copy c ON c.vendor_id = ids.id"
                + " LEFT JOIN (SELECT vendor_id, count(*) AS n FROM videos WHERE vendor_id = ANY (?::uuid[])"
                + " AND status IN ('AVAILABLE', 'PREPARING') GROUP BY vendor_id) v ON v.vendor_id = ids.id"
                + " WHERE c.vendor_id IS NOT NULL OR v.vendor_id IS NOT NULL",
                (ResultSet rs) -> {
                    found.put(rs.getObject("id", UUID.class), new Stats(rs.getLong("videos"),
                            rs.getLong("subscribers")));
                }, array, array);
        return found;
    }

    /** The shown channels of {@code ids} with their AVAILABLE videos counted (one GROUP BY), in the order asked. */
    public List<ChannelRow> byIds(List<UUID> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        String array = ids.stream().map(UUID::toString).collect(Collectors.joining(",", "{", "}"));
        Map<UUID, ChannelRow> found = new HashMap<>();
        sql.query("SELECT c.vendor_id, coalesce(c.channel_name, '') AS name, c.subscribers, count(v.id) AS videos"
                + " FROM vendor_copy c LEFT JOIN videos v ON v.vendor_id = c.vendor_id AND v.status = 'AVAILABLE'"
                + " WHERE c.vendor_id = ANY (?::uuid[]) AND c.status IN " + SHOWN
                + " GROUP BY c.vendor_id, c.channel_name, c.subscribers", ChannelStore::row, array)
                .forEach(row -> found.put(row.id(), row));
        List<ChannelRow> ordered = new ArrayList<>();
        for (UUID id : ids) {
            ChannelRow row = found.get(id);
            if (row != null) {
                ordered.add(row);
            }
        }
        return ordered;
    }

    private static ChannelRow row(ResultSet rs, int n) throws SQLException {
        return new ChannelRow(rs.getObject("vendor_id", UUID.class), rs.getString("name"), rs.getLong("subscribers"),
                rs.getInt("videos"));
    }
}
