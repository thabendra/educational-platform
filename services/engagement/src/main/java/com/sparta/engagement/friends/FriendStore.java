package com.sparta.engagement.friends;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * The SQL of the friends (ENG-03, ENG-04, §5.14 Flow 14, §8.9): the pair row, read FOR UPDATE so two calls on one pair
 * take turns, and the counters, whose conditional updates keep the limits under parallel calls (NFR-DI-06). The
 * caller's transaction holds it all: a limit that fails rolls back the row and the event too.
 */
@Repository
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class FriendStore {

    static final String PENDING = "PENDING";
    static final String FRIENDS = "FRIENDS";
    static final String DECLINED = "DECLINED";

    /** A customer as the reply and the events show them; only public data (never email). */
    public record Person(UUID id, String username, String firstName, String lastName) {
    }

    /**
     * A pair's row as a send needs it.
     *
     * @param declinedRecently DECLINED within the wait days (D207 a: the database's clock, in the locking query)
     */
    public record Pair(UUID id, UUID requesterId, String status, boolean declinedRecently, long version) {
    }

    /** An ACTIVE customer of user_copy (FR-FR-02): an admin, a vendor, a suspended or removed one is not found. */
    private static final String ACTIVE_CUSTOMER = "SELECT user_id, username, first_name, last_name FROM user_copy"
            + " WHERE user_id = ? AND role = 'CUSTOMER' AND status = 'ACTIVE'";
    private static final String USERNAME = "SELECT username FROM user_copy WHERE user_id = ?";
    /** AreFriends' bound in the database (ENG-06, D225 a): slower is a QueryTimeoutException, answered UNAVAILABLE. */
    static final String ARE_FRIENDS_TIMEOUT = "500ms";
    private static final String SET_ARE_FRIENDS_TIMEOUT = "SET LOCAL statement_timeout = '" + ARE_FRIENDS_TIMEOUT + "'";
    /** One lookup on friend_pairs_pair_uk (ENG-06). */
    private static final String ARE_FRIENDS = "SELECT EXISTS (SELECT 1 FROM friend_pairs"
            + " WHERE user_lo = ? AND user_hi = ? AND status = 'FRIENDS')";
    /** Anyone in user_copy, whatever their role or status: the card of a reply (ENG-04, D214 a). */
    private static final String PERSON = "SELECT user_id, username, first_name, last_name FROM user_copy"
            + " WHERE user_id = ?";
    private static final String LOCK_PAIR = "SELECT id, requester_id, status,"
            + " (status = 'DECLINED' AND declined_at > now() - make_interval(days => ?)) AS declined_recently, version"
            + " FROM friend_pairs WHERE user_lo = ? AND user_hi = ? FOR UPDATE";
    private static final String INSERT_PAIR = "INSERT INTO friend_pairs (id, user_lo, user_hi, requester_id, status)"
            + " VALUES (?, ?, ?, ?, 'PENDING') ON CONFLICT (user_lo, user_hi) DO NOTHING";
    /** A decline turned into a new request: created_at, a common column, never changes. */
    private static final String REUSE_PAIR = "UPDATE friend_pairs SET requester_id = ?, status = 'PENDING',"
            + " declined_at = NULL, requested_at = now(), version = version + 1 WHERE id = ? RETURNING version";
    private static final String TO_FRIENDS = "UPDATE friend_pairs SET status = 'FRIENDS', friends_since = now(),"
            + " version = version + 1 WHERE id = ? AND status = 'PENDING' RETURNING version";
    private static final String TO_DECLINED = "UPDATE friend_pairs SET status = 'DECLINED', declined_at = now(),"
            + " version = version + 1 WHERE id = ? AND status = 'PENDING' RETURNING version";
    private static final String DELETE_FRIENDS = "DELETE FROM friend_pairs WHERE id = ? AND status = 'FRIENDS'";
    private static final String DROP_FRIEND = "UPDATE user_counters SET friends = friends - 1"
            + " WHERE user_id = ? AND friends > 0";
    private static final String DELETE_PENDING = "DELETE FROM friend_pairs WHERE id = ? AND status = 'PENDING'"
            + " RETURNING version";
    private static final String ADD_COUNTERS = "INSERT INTO user_counters (user_id) VALUES (?)"
            + " ON CONFLICT (user_id) DO NOTHING";
    /** Both people's counters locked smaller id first, so two accepts from opposite sides wait, never deadlock. */
    private static final String LOCK_COUNTERS = "SELECT user_id FROM user_counters WHERE user_id IN (?, ?)"
            + " ORDER BY user_id FOR UPDATE";
    private static final String FRIEND_COUNT = "SELECT friends FROM user_counters WHERE user_id = ?";
    private static final String ADD_PENDING_SENT = "UPDATE user_counters SET pending_sent = pending_sent + 1"
            + " WHERE user_id = ? AND pending_sent < ?";
    private static final String DROP_PENDING_SENT = "UPDATE user_counters SET pending_sent = pending_sent - 1"
            + " WHERE user_id = ? AND pending_sent > 0";
    private static final String ADD_FRIEND = "UPDATE user_counters SET friends = friends + 1"
            + " WHERE user_id = ? AND friends < ?";

    private final JdbcTemplate sql;

    public FriendStore(JdbcTemplate sql) {
        this.sql = sql;
    }

    /**
     * Whether {@code a} sorts before {@code b} as PostgreSQL sorts uuid (unsigned bytes), the order of user_lo <
     * user_hi and of the counters' locks. UUID.compareTo compares signed numbers and differs when a first bit is 1.
     */
    public static boolean before(UUID a, UUID b) {
        int high = Long.compareUnsigned(a.getMostSignificantBits(), b.getMostSignificantBits());
        return high != 0 ? high < 0 : Long.compareUnsigned(a.getLeastSignificantBits(), b.getLeastSignificantBits()) < 0;
    }

    /**
     * Whether a and b are friends now (ENG-06): a FRIENDS row of their pair, read from the primary in its own read-only
     * transaction with no cache, so one removed a moment ago is already false. The same id twice is false.
     */
    @Transactional(readOnly = true)
    public boolean areFriends(UUID a, UUID b) {
        if (a.equals(b)) {
            return false;
        }
        sql.execute(SET_ARE_FRIENDS_TIMEOUT);
        UUID lo = before(a, b) ? a : b;
        UUID hi = lo.equals(a) ? b : a;
        return Boolean.TRUE.equals(sql.queryForObject(ARE_FRIENDS, Boolean.class, lo, hi));
    }

    /** The customer, if they are an ACTIVE CUSTOMER in user_copy. */
    public Optional<Person> activeCustomer(UUID userId) {
        return sql.query(ACTIVE_CUSTOMER, (rs, n) -> new Person(rs.getObject("user_id", UUID.class),
                rs.getString("username"), rs.getString("first_name"), rs.getString("last_name")), userId)
                .stream().findFirst();
    }

    /** The person's card from user_copy at any status; the id only when the copy has no row (D214 a). */
    public Person person(UUID userId) {
        return copied(userId).orElse(new Person(userId, null, null, null));
    }

    /** The person's card, if user_copy has them (any role or status). */
    public Optional<Person> copied(UUID userId) {
        return sql.query(PERSON, (rs, n) -> new Person(rs.getObject("user_id", UUID.class),
                rs.getString("username"), rs.getString("first_name"), rs.getString("last_name")), userId)
                .stream().findFirst();
    }

    /** The username the events carry; "" when the copy has none yet (it comes with account.created). */
    public String username(UUID userId) {
        return sql.query(USERNAME, (rs, n) -> rs.getString("username"), userId).stream().findFirst()
                .filter(name -> name != null).orElse("");
    }

    /** The pair's row, locked until the transaction ends; empty when the pair has none. */
    public Optional<Pair> lockPair(UUID lo, UUID hi, int declinedWaitDays) {
        return sql.query(LOCK_PAIR, (rs, n) -> new Pair(rs.getObject("id", UUID.class),
                rs.getObject("requester_id", UUID.class), rs.getString("status"),
                rs.getBoolean("declined_recently"), rs.getLong("version")), declinedWaitDays, lo, hi)
                .stream().findFirst();
    }

    /** A new PENDING row at version 0; false when the other person's insert won the same moment. */
    public boolean insertPair(UUID id, UUID lo, UUID hi, UUID requesterId) {
        return sql.update(INSERT_PAIR, id, lo, hi, requesterId) == 1;
    }

    /** A DECLINED row as a new request from {@code requesterId}; its new version. */
    public long reusePair(UUID pairId, UUID requesterId) {
        return sql.queryForObject(REUSE_PAIR, Long.class, requesterId, pairId);
    }

    /** PENDING → FRIENDS; its new version, empty when the row was no longer PENDING. */
    public Optional<Long> toFriends(UUID pairId) {
        return sql.query(TO_FRIENDS, (rs, n) -> rs.getLong("version"), pairId).stream().findFirst();
    }

    /** PENDING → DECLINED with declined_at; its new version, empty when the row was no longer PENDING. */
    public Optional<Long> toDeclined(UUID pairId) {
        return sql.query(TO_DECLINED, (rs, n) -> rs.getLong("version"), pairId).stream().findFirst();
    }

    /** A PENDING row deleted (a cancel); the version it had, empty when it was no longer PENDING. */
    public Optional<Long> deletePending(UUID pairId) {
        return sql.query(DELETE_PENDING, (rs, n) -> rs.getLong("version"), pairId).stream().findFirst();
    }

    /** A FRIENDS row deleted (a removed friend, ENG-05); false when it was no longer FRIENDS. */
    public boolean deleteFriends(UUID pairId) {
        return sql.update(DELETE_FRIENDS, pairId) == 1;
    }

    /** One friend fewer, never below 0. */
    public void dropFriend(UUID userId) {
        sql.update(DROP_FRIEND, userId);
    }

    /** The counters rows, made at 0 where missing (first use), in the order given. */
    public void addCounters(UUID... userIds) {
        for (UUID userId : userIds) {
            sql.update(ADD_COUNTERS, userId);
        }
    }

    /** Both counters rows locked in the fixed order (they must exist: {@link #addCounters} first). */
    public void lockCounters(UUID a, UUID b) {
        List<UUID> locked = sql.query(LOCK_COUNTERS, (rs, n) -> rs.getObject("user_id", UUID.class), a, b);
        if (locked.size() != 2) {
            throw new IllegalStateException("user_counters rows missing: " + locked.size() + " of 2");
        }
    }

    /** The friends the customer has (their counters row must exist). */
    public int friendCount(UUID userId) {
        return sql.queryForObject(FRIEND_COUNT, Integer.class, userId);
    }

    /** One more request waiting; false when the customer already has {@code max}. */
    public boolean addPendingSent(UUID userId, int max) {
        return sql.update(ADD_PENDING_SENT, userId, max) == 1;
    }

    /** One request fewer waiting, never below 0. */
    public void dropPendingSent(UUID userId) {
        sql.update(DROP_PENDING_SENT, userId);
    }

    /** One more friend; false when the customer already has {@code max}. */
    public boolean addFriend(UUID userId, int max) {
        return sql.update(ADD_FRIEND, userId, max) == 1;
    }
}
