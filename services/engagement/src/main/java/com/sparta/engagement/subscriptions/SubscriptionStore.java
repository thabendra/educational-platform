package com.sparta.engagement.subscriptions;

import java.util.List;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The SQL of the subscriptions (ENG-07, §5.13, §8.9): the row, my user_counters.subscriptions, the channel's
 * channel_counters and its count_dirty mark. The caller's transaction holds it all: a limit that fails rolls back the
 * row too. Every change locks in one order, the row, then my counters, then the channel's, so none waits in a cycle.
 */
@Repository
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class SubscriptionStore {

    /** One channel's state for one viewer; subscribedByMe false when the viewer is null (not a customer). */
    public record State(UUID channelId, boolean subscribedByMe, long subscribers) {
    }

    /** A vendor whose channel can be followed: ACTIVE or SUSPENDED (a suspended vendor's channel stays, E-4). */
    private static final String CHANNEL = "SELECT EXISTS (SELECT 1 FROM user_copy WHERE user_id = ?"
            + " AND role = 'VENDOR' AND status IN ('ACTIVE', 'SUSPENDED'))";
    private static final String INSERT = "INSERT INTO subscriptions (user_id, channel_id) VALUES (?, ?)"
            + " ON CONFLICT (user_id, channel_id) DO NOTHING";
    private static final String DELETE = "DELETE FROM subscriptions WHERE user_id = ? AND channel_id = ?"
            + " RETURNING channel_id";
    private static final String ADD_COUNTERS = "INSERT INTO user_counters (user_id) VALUES (?)"
            + " ON CONFLICT (user_id) DO NOTHING";
    /** The limit under parallel calls (NFR-DI-06): a waiting UPDATE checks the condition again once the lock is free. */
    private static final String ADD_SUBSCRIPTION = "UPDATE user_counters SET subscriptions = subscriptions + 1"
            + " WHERE user_id = ? AND subscriptions < ?";
    private static final String DROP_SUBSCRIPTION = "UPDATE user_counters SET subscriptions = subscriptions - 1"
            + " WHERE user_id = ? AND subscriptions > 0";
    private static final String CHANNEL_UP = "INSERT INTO channel_counters (channel_id, subscribers, version)"
            + " VALUES (?, 1, 1) ON CONFLICT (channel_id) DO UPDATE"
            + " SET subscribers = channel_counters.subscribers + 1, version = channel_counters.version + 1"
            + " RETURNING subscribers";
    /** Never below 0; the version moves anyway, so the next totals (ENG-11) carry the true count. */
    private static final String CHANNEL_DOWN = "UPDATE channel_counters SET subscribers = GREATEST(subscribers - 1, 0),"
            + " version = version + 1 WHERE channel_id = ? RETURNING subscribers";
    private static final String MARK_DIRTY = "INSERT INTO count_dirty (item_type, item_id) VALUES ('CHANNEL', ?)"
            + " ON CONFLICT (item_type, item_id) DO NOTHING";
    private static final String COUNT = "SELECT subscribers FROM channel_counters WHERE channel_id = ?";
    /** One state per id given, in its order; unknown channels false and 0 (D227 a). */
    private static final String STATES = "SELECT i.id, (s.user_id IS NOT NULL) AS mine,"
            + " COALESCE(c.subscribers, 0) AS subscribers FROM unnest(?::uuid[]) WITH ORDINALITY AS i(id, n)"
            + " LEFT JOIN subscriptions s ON s.user_id = ?::uuid AND s.channel_id = i.id"
            + " LEFT JOIN channel_counters c ON c.channel_id = i.id ORDER BY i.n";

    private final JdbcTemplate sql;

    public SubscriptionStore(JdbcTemplate sql) {
        this.sql = sql;
    }

    /** Whether the id is a vendor's channel one may follow. */
    public boolean channel(UUID channelId) {
        return Boolean.TRUE.equals(sql.queryForObject(CHANNEL, Boolean.class, channelId));
    }

    /** The row, if it was not there; false for a repeat. */
    public boolean insert(UUID userId, UUID channelId) {
        return sql.update(INSERT, userId, channelId) == 1;
    }

    /** The row gone, if it was there; false for a repeat. */
    public boolean delete(UUID userId, UUID channelId) {
        return !sql.queryForList(DELETE, UUID.class, userId, channelId).isEmpty();
    }

    /** One subscription more, unless {@code max} is reached (false: nothing changed). */
    public boolean addSubscription(UUID userId, int max) {
        sql.update(ADD_COUNTERS, userId);
        return sql.update(ADD_SUBSCRIPTION, userId, max) == 1;
    }

    /** One subscription fewer, never below 0. */
    public void dropSubscription(UUID userId) {
        sql.update(DROP_SUBSCRIPTION, userId);
    }

    /** The channel's total after one more, with its version + 1 and the dirty mark. */
    public long channelUp(UUID channelId) {
        Long subscribers = sql.queryForObject(CHANNEL_UP, Long.class, channelId);
        sql.update(MARK_DIRTY, channelId);
        return subscribers == null ? 0 : subscribers;
    }

    /** The channel's total after one fewer, with its version + 1 and the dirty mark. */
    public long channelDown(UUID channelId) {
        List<Long> subscribers = sql.queryForList(CHANNEL_DOWN, Long.class, channelId);
        sql.update(MARK_DIRTY, channelId);
        return subscribers.isEmpty() ? 0 : subscribers.getFirst();
    }

    /** The channel's total now; 0 without a row. */
    public long count(UUID channelId) {
        return sql.queryForList(COUNT, Long.class, channelId).stream().findFirst().orElse(0L);
    }

    /** The states of the channels for the viewer (null: not a customer, never subscribed). */
    public List<State> states(UUID viewer, List<UUID> channelIds) {
        return sql.query(STATES, (rs, n) -> new State(rs.getObject("id", UUID.class), rs.getBoolean("mine"),
                rs.getLong("subscribers")), channelIds.toArray(UUID[]::new), viewer);
    }
}
