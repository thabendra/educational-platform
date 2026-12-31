package com.sparta.video.home;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The cards of home (VID-13, FR-HF-01, FR-HF-06): AVAILABLE videos only, with the channel's name from Video's copy.
 * Latest is newest published first, then the id, on videos_latest_idx; a later page starts after the last card.
 * The subscribed channels' videos are the same order, on videos_channel_idx (VID-14).
 */
@Repository
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class FeedStore {

    /** One card; the web app builds the thumbnail address and the age. */
    public record Card(UUID id, String title, String thumbnailKey, UUID vendorId, String channelName,
            int durationSec, long viewCount, Instant publishedAt) {
    }

    /** Where a later page starts: after this card. */
    public record After(Instant publishedAt, UUID id) {
    }

    private static final String CARD = "SELECT v.id, v.title, v.thumbnail_key, v.vendor_id,"
            + " coalesce(c.channel_name, '') AS channel_name, coalesce(v.duration_s, 0) AS duration_s, v.view_count,"
            + " v.published_at FROM videos v LEFT JOIN vendor_copy c ON c.vendor_id = v.vendor_id"
            + " WHERE v.status = 'AVAILABLE'";

    private final JdbcTemplate sql;

    public FeedStore(JdbcTemplate sql) {
        this.sql = sql;
    }

    /** Up to {@code limit} cards, newest first, after {@code after} (null: from the top). */
    public List<Card> latest(After after, int limit) {
        if (after == null) {
            return sql.query(CARD + " ORDER BY v.published_at DESC, v.id DESC LIMIT ?", FeedStore::card, limit);
        }
        return sql.query(CARD + " AND (v.published_at, v.id) < (?, ?) ORDER BY v.published_at DESC, v.id DESC LIMIT ?",
                FeedStore::card, after.publishedAt().atOffset(ZoneOffset.UTC), after.id(), limit);
    }

    /** Up to {@code limit} cards of the channels {@code vendorIds}, newest first, after {@code after} (null: the top). */
    public List<Card> ofChannels(List<UUID> vendorIds, After after, int limit) {
        if (vendorIds.isEmpty()) {
            return List.of();
        }
        String channels = array(vendorIds);
        String order = " ORDER BY v.published_at DESC, v.id DESC LIMIT ?";
        if (after == null) {
            return sql.query(CARD + " AND v.vendor_id = ANY (?::uuid[])" + order, FeedStore::card, channels, limit);
        }
        return sql.query(CARD + " AND v.vendor_id = ANY (?::uuid[]) AND (v.published_at, v.id) < (?, ?)" + order,
                FeedStore::card, channels, after.publishedAt().atOffset(ZoneOffset.UTC), after.id(), limit);
    }

    /** The AVAILABLE cards of {@code ids}, in the order asked; a missing or other id is left out. */
    public List<Card> cards(List<UUID> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        Map<UUID, Card> found = new HashMap<>();
        sql.query(CARD + " AND v.id = ANY (?::uuid[])", FeedStore::card, array(ids)).forEach(c -> found.put(c.id(), c));
        List<Card> ordered = new ArrayList<>();
        for (UUID id : ids) {
            Card card = found.get(id);
            if (card != null) {
                ordered.add(card);
            }
        }
        return ordered;
    }

    /** A PostgreSQL uuid[] literal; UUIDs hold only hex digits and dashes. */
    private static String array(List<UUID> ids) {
        return ids.stream().map(UUID::toString).collect(Collectors.joining(",", "{", "}"));
    }

    private static Card card(ResultSet rs, int row) throws SQLException {
        OffsetDateTime published = rs.getObject("published_at", OffsetDateTime.class);
        return new Card(rs.getObject("id", UUID.class), rs.getString("title"), rs.getString("thumbnail_key"),
                rs.getObject("vendor_id", UUID.class), rs.getString("channel_name"), rs.getInt("duration_s"),
                rs.getLong("view_count"), published == null ? null : published.toInstant());
    }
}
