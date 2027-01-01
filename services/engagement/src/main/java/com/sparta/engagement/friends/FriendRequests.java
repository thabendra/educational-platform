package com.sparta.engagement.friends;

import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.sparta.contracts.events.EngagementFriendRequested;
import com.sparta.contracts.events.EventTypes;
import com.sparta.engagement.friends.FriendStore.Pair;
import com.sparta.engagement.friends.FriendStore.Person;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.id.Ids;
import com.sparta.platform.outbox.Outbox;

/**
 * Sending a friend request (ENG-03, §5.14 Flow 14, FR-FR-03, FR-FR-08 to FR-FR-11, NFR-DI-06), in one transaction:
 * the pair row, the counters and the event.
 *
 * <ol>
 *   <li>The recipient must be an ACTIVE CUSTOMER in user_copy and not the sender, else NOT_FOUND (the same answer for
 *       every missing case, NFR-PR-03).</li>
 *   <li>The pair's row, (user_lo, user_hi) = the two ids sorted, read FOR UPDATE.</li>
 *   <li>No row: a new PENDING one (ON CONFLICT DO NOTHING). If the other person's insert won the same moment, the row
 *       is read again and handled as below.</li>
 *   <li>A row: see {@link #next}.</li>
 *   <li>A new or reused request: the sender below engagement.friends.max friends (FRIEND_LIMIT), pending_sent + 1
 *       below engagement.friends.pending-sent-max (PENDING_LIMIT), engagement.friend_requested in the outbox. A limit
 *       throws, which rolls back the row too.</li>
 * </ol>
 *
 * <p>Repeats create nothing and send no event (FR-FR-11): a double click finds its own PENDING row.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class FriendRequests {

    /** The relation a send ends in, as the reply gives it. */
    public enum Relation { REQUEST_SENT, FRIENDS }

    /** What a send did (the metric's result, step 2). */
    public enum Outcome { SENT, REPEAT, CROSSED }

    /** The send's reply: the recipient's card, the relation and what was done. */
    public record Sent(Person person, Relation relation, Outcome outcome) {
    }

    /** What step 4 does with an existing row. */
    enum Step { REPEAT_SENT, REPEAT_FRIENDS, ACCEPT, DECLINED_RECENTLY, REUSE }

    /** Tries of the insert when the row the other insert made is gone again before it is read (very rare). */
    private static final int TRIES = 3;

    private final FriendStore store;
    private final FriendAccept accept;
    private final Outbox outbox;
    private final FriendSettings settings;

    public FriendRequests(FriendStore store, FriendAccept accept, Outbox outbox, FriendSettings settings) {
        this.store = store;
        this.accept = accept;
        this.outbox = outbox;
        this.settings = settings;
    }

    /** {@code me} asks {@code personId} to be friends. */
    @Transactional
    public Sent send(UUID me, UUID personId) {
        Person person = (personId == null || personId.equals(me) ? Optional.<Person>empty()
                : store.activeCustomer(personId)).orElseThrow(() -> new SpartaException(ErrorCode.NOT_FOUND));
        UUID lo = FriendStore.before(me, personId) ? me : personId;   // PostgreSQL's uuid order
        UUID hi = lo.equals(me) ? personId : me;
        for (int tries = 0; tries < TRIES; tries++) {
            Optional<Pair> row = store.lockPair(lo, hi, settings.declinedWaitDays());
            if (row.isPresent()) {
                return handle(row.get(), me, person);
            }
            UUID pairId = Ids.newId();
            if (store.insertPair(pairId, lo, hi, me)) {
                return request(pairId, 0L, me, person);
            }
        }
        throw new IllegalStateException("friend pair neither inserted nor found after " + TRIES + " tries");
    }

    private Sent handle(Pair pair, UUID me, Person person) {
        return switch (next(pair, me)) {
            case REPEAT_SENT -> new Sent(person, Relation.REQUEST_SENT, Outcome.REPEAT);
            case REPEAT_FRIENDS -> new Sent(person, Relation.FRIENDS, Outcome.REPEAT);
            case ACCEPT -> {
                accept.accept(pair.id(), person.id(), me);
                yield new Sent(person, Relation.FRIENDS, Outcome.CROSSED);
            }
            case DECLINED_RECENTLY -> throw new SpartaException(ErrorCode.DECLINED_RECENTLY);
            case REUSE -> request(pair.id(), store.reusePair(pair.id(), me), me, person);
        };
    }

    /**
     * Step 4, the state table (FR-FR-08, FR-FR-09, FR-FR-11).
     *
     * <ul>
     *   <li>PENDING sent by me: a repeat, REQUEST_SENT.</li>
     *   <li>PENDING sent by them: a crossed request, accepted now (D206 a).</li>
     *   <li>FRIENDS: a repeat, FRIENDS.</li>
     *   <li>DECLINED, I asked, within the wait days: DECLINED_RECENTLY.</li>
     *   <li>DECLINED after the wait, or I was the one who declined: the row becomes my new request.</li>
     * </ul>
     */
    static Step next(Pair pair, UUID me) {
        boolean mine = pair.requesterId().equals(me);
        return switch (pair.status()) {
            case FriendStore.PENDING -> mine ? Step.REPEAT_SENT : Step.ACCEPT;
            case FriendStore.FRIENDS -> Step.REPEAT_FRIENDS;
            case FriendStore.DECLINED -> mine && pair.declinedRecently() ? Step.DECLINED_RECENTLY : Step.REUSE;
            default -> throw new IllegalStateException("unknown friend_pairs status " + pair.status());
        };
    }

    private Sent request(UUID pairId, long version, UUID me, Person person) {
        store.addCounters(me);
        if (store.friendCount(me) >= settings.max()) {
            throw new SpartaException(ErrorCode.FRIEND_LIMIT);   // it could never be accepted
        }
        if (!store.addPendingSent(me, settings.pendingSentMax())) {
            throw new SpartaException(ErrorCode.PENDING_LIMIT);
        }
        outbox.add(EventTypes.ENGAGEMENT_FRIEND_REQUESTED, pairId, version,
                new EngagementFriendRequested(me, person.id(), store.username(me)));
        return new Sent(person, Relation.REQUEST_SENT, Outcome.SENT);
    }
}
