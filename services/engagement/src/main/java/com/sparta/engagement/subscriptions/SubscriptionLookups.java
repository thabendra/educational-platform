package com.sparta.engagement.subscriptions;

import java.util.List;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * The subscriptions as other services read them (ENG-08): Video's home feed and Notification's new-video fan-out. Each
 * read runs on the primary in its own read-only transaction, at most {@value #TIMEOUT} in the database (D233 a):
 * slower is a QueryTimeoutException, answered UNAVAILABLE.
 */
@Repository
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class SubscriptionLookups {

    static final String TIMEOUT = "500ms";
    /** The most channels one customer follows (FR-SB-06); the contract's bound on channel_ids. */
    static final int MAX_CHANNELS = 1000;

    /** A page of subscribers and the last id when more follow (null at the end). */
    public record Subscribers(List<UUID> userIds, UUID next) {
    }

    private static final String SET_TIMEOUT = "SET LOCAL statement_timeout = '" + TIMEOUT + "'";
    /** Newest first, without DELETED channels; a channel user_copy lacks stays (D231 a, as My subscriptions). */
    private static final String CHANNELS = "SELECT s.channel_id FROM subscriptions s"
            + " LEFT JOIN user_copy u ON u.user_id = s.channel_id"
            + " WHERE s.user_id = ? AND u.status IS DISTINCT FROM 'DELETED'"
            + " ORDER BY s.created_at DESC, s.channel_id DESC LIMIT " + MAX_CHANNELS;
    /** Keyset by user id on subscriptions_channel_idx: a resumed fan-out never doubles anyone. */
    private static final String SUBSCRIBERS = "SELECT user_id FROM subscriptions"
            + " WHERE channel_id = ? AND (?::uuid IS NULL OR user_id > ?::uuid) ORDER BY user_id LIMIT ?";

    private final JdbcTemplate sql;

    public SubscriptionLookups(JdbcTemplate sql) {
        this.sql = sql;
    }

    /** The channels the customer follows, newest subscription first. */
    @Transactional(readOnly = true)
    public List<UUID> channels(UUID userId) {
        sql.execute(SET_TIMEOUT);
        return sql.queryForList(CHANNELS, UUID.class, userId);
    }

    /** Up to {@code size} subscribers after {@code after} (null: from the start), in user id order. */
    @Transactional(readOnly = true)
    public Subscribers subscribers(UUID channelId, UUID after, int size) {
        sql.execute(SET_TIMEOUT);
        List<UUID> rows = sql.queryForList(SUBSCRIBERS, UUID.class, channelId, after, after, size + 1);
        boolean more = rows.size() > size;
        List<UUID> page = more ? rows.subList(0, size) : rows;
        return new Subscribers(List.copyOf(page), more ? page.getLast() : null);
    }
}
