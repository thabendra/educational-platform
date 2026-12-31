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
 * The subscribed channels' videos are the same order, on videos_channel_idx (VID-14), and so are a channel's page and
 * the search results (VID-15).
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

    /** A shown vendor: a removed or not yet active one is in no search, channel page or channel list (D170 a). */
    static final String SHOWN = "('ACTIVE', 'SUSPENDED')";
    private static final String NEWEST = " ORDER BY v.published_at DESC, v.id DESC LIMIT ?";

    private static final String CARD = "SELECT v.id, v.title, v.thumbnail_key, v.vendor_id,"
            + " coalesce(c.channel_name, '') AS channel_name, coalesce(v.duration_s, 0) AS duration_s, v.view_count,"
            + " v.published_at FROM videos v LEFT JOIN vendor_copy c ON c.vendor_id = v.vendor_id"
            + " WHERE v.status = 'AVAILABLE'";

    /** The cards of some channels (VID-14), newest first; the second form after a card. */
    private static final String OF_CHANNELS = CARD + " AND v.vendor_id = ANY (?::uuid[])";
    private static final String OF_CHANNELS_FIRST = OF_CHANNELS + NEWEST;
    private static final String OF_CHANNELS_AFTER = OF_CHANNELS + " AND (v.published_at, v.id) < (?, ?)" + NEWEST;

    /** Search (VID-15, D169 a): title matches UNION the videos of matching shown channels, newest first. */
    private static final String SEARCH = CARD + " AND c.status IN " + SHOWN + " AND v.id IN (SELECT m.id FROM"
            + " (SELECT t.id FROM videos t WHERE t.status = 'AVAILABLE' AND lower(t.title) LIKE ? UNION SELECT n.id"
            + " FROM videos n JOIN vendor_copy nc ON nc.vendor_id = n.vendor_id WHERE n.status = 'AVAILABLE'"
            + " AND nc.status IN " + SHOWN + " AND lower(nc.channel_name) LIKE ?) m)";
    private static final String SEARCH_FIRST = SEARCH + NEWEST;
    private static final String SEARCH_AFTER = SEARCH + " AND (v.published_at, v.id) < (?, ?)" + NEWEST;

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
        if (after == null) {
            return sql.query(OF_CHANNELS_FIRST, FeedStore::card, channels, limit);
        }
        return sql.query(OF_CHANNELS_AFTER, FeedStore::card, channels, after.publishedAt().atOffset(ZoneOffset.UTC), after.id(), limit);
    }

    /**
     * Search results (D169 a): videos whose title contains {@code like}, and videos of shown channels whose name
     * contains it, as two indexed parts (the trigram indexes), then newest first after {@code after}.
     *
     * @param like the lower-case text, escaped ({@link #like}), within %…%
     */
    public List<Card> search(String like, After after, int limit) {
        if (after == null) {
            return sql.query(SEARCH_FIRST, FeedStore::card, like, like, limit);
        }
        return sql.query(SEARCH_AFTER, FeedStore::card, like, like,
                after.publishedAt().atOffset(ZoneOffset.UTC), after.id(), limit);
    }

    /** Up to {@code max} distinct titles of shown AVAILABLE videos containing {@code like}, closest to {@code text} first. */
    public List<String> suggestions(String like, String text, int max) {
        return sql.queryForList("SELECT title FROM (SELECT v.title, max(similarity(lower(v.title), ?)) AS closeness"
                + " FROM videos v JOIN vendor_copy c ON c.vendor_id = v.vendor_id WHERE v.status = 'AVAILABLE'"
                + " AND c.status IN " + SHOWN + " AND lower(v.title) LIKE ? GROUP BY v.title) s"
                + " ORDER BY closeness DESC, title LIMIT ?", String.class, text, like, max);
    }

    /** {@code text} for LIKE: %, _ and \ match only themselves, within %…%. */
    public static String like(String text) {
        return "%" + text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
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
