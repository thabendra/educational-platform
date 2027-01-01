package com.sparta.engagement.friends;

import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.sparta.contracts.engagement.v1.Relation;
import com.sparta.contracts.events.EngagementFriendRequestCancelled;
import com.sparta.contracts.events.EngagementFriendRequestDeclined;
import com.sparta.contracts.events.EventTypes;
import com.sparta.engagement.friends.FriendStore.Pair;
import com.sparta.engagement.friends.FriendStore.Person;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.outbox.Outbox;

/**
 * Answering a friend request (ENG-04, §5.14, FR-FR-04, FR-FR-05, FR-NT-05, CR-07, CR-23): accept or decline one sent
 * to me, cancel one I sent. Each in one transaction on the pair row locked FOR UPDATE, so of an accept, a cancel and a
 * second device at once the first wins and the others see what it left; see {@link #next} for the table.
 *
 * <ul>
 *   <li>Accept: the accept steps of {@link FriendAccept}; the requester's status is not looked at (CR-07).</li>
 *   <li>Decline: DECLINED with declined_at, the requester's pending_sent − 1, engagement.friend_request_declined
 *       {from = requester, to = me}; only Notification gets it, to finish my notice: the sender isn't told (CR-23).
 *       The row serves ENG-03's 7-day rule and is purged by ENG-14.</li>
 *   <li>Cancel: the row deleted, my pending_sent − 1, engagement.friend_request_cancelled {from = me, to}, at the
 *       row's version + 1 (D216 a: a change after the request).</li>
 * </ul>
 *
 * <p>The reply is the other person's card at any status (D214 a) and the relation after the answer.
 *
 * <p>ENG-05, removing a friend (FR-FR-07, FR-GR-13): see {@link #remove}.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class FriendAnswers {

    /** What the customer does. */
    public enum Action { ACCEPT, DECLINE, CANCEL }

    /** What is done with the row: change it, answer as it is, or ALREADY_HANDLED. */
    enum Step { ACCEPT, IS_FRIENDS, DECLINE, IS_DECLINED, CANCEL, ALREADY_HANDLED }

    /** The answer's reply. */
    public record Answer(Person person, Relation relation) {
    }

    private final FriendStore store;
    private final FriendAccept accept;
    private final Outbox outbox;
    private final FriendSettings settings;

    public FriendAnswers(FriendStore store, FriendAccept accept, Outbox outbox, FriendSettings settings) {
        this.store = store;
        this.accept = accept;
        this.outbox = outbox;
        this.settings = settings;
    }

    /** {@code me} answers {@code personId}'s request, or cancels mine to them. */
    @Transactional
    public Answer answer(Action action, UUID me, UUID personId) {
        if (personId == null || personId.equals(me)) {
            throw new SpartaException(ErrorCode.ALREADY_HANDLED);   // there is never a pair with myself
        }
        UUID lo = FriendStore.before(me, personId) ? me : personId;
        UUID hi = lo.equals(me) ? personId : me;
        Optional<Pair> pair = store.lockPair(lo, hi, settings.declinedWaitDays());
        Step step = next(action, pair, me);
        Relation relation = switch (step) {
            case ACCEPT -> {
                accept.accept(pair.orElseThrow().id(), personId, me);
                yield Relation.FRIENDS;
            }
            case IS_FRIENDS -> Relation.FRIENDS;
            case DECLINE -> {
                decline(pair.orElseThrow(), me, personId);
                yield Relation.NONE;
            }
            case CANCEL -> {
                cancel(pair.orElseThrow(), me, personId);
                yield Relation.NONE;
            }
            case IS_DECLINED -> Relation.NONE;
            case ALREADY_HANDLED -> throw new SpartaException(ErrorCode.ALREADY_HANDLED);
        };
        return new Answer(store.person(personId), relation);
    }

    /**
     * {@code me} removes the friend {@code personId} (FR-FR-07): the FRIENDS row deleted, so a later request starts
     * fresh, and both friends counters − 1, made and locked smaller id first as the accept steps do. No event: the
     * other person is not told, and groups are untouched (Chat checks AreFriends only on new invites, FR-GR-13).
     * Not friends (never, or already removed from either side) is NONE without an error; someone user_copy lacks is
     * NOT_FOUND.
     */
    @Transactional
    public Answer remove(UUID me, UUID personId) {
        Person person = (personId == null ? Optional.<Person>empty() : store.copied(personId))
                .orElseThrow(() -> new SpartaException(ErrorCode.NOT_FOUND));
        if (!personId.equals(me)) {
            UUID lo = FriendStore.before(me, personId) ? me : personId;
            UUID hi = lo.equals(me) ? personId : me;
            Optional<Pair> pair = store.lockPair(lo, hi, settings.declinedWaitDays());
            if (pair.isPresent() && FriendStore.FRIENDS.equals(pair.get().status())) {
                store.addCounters(lo, hi);
                store.lockCounters(lo, hi);
                store.dropFriend(lo);
                store.dropFriend(hi);
                store.deleteFriends(pair.get().id());
            }
        }
        return new Answer(person, Relation.NONE);
    }

    /**
     * The answer state table (ENG-04).
     *
     * <ul>
     *   <li>Accept: PENDING sent by them → the accept steps; FRIENDS → FRIENDS again (a second click, set-state).</li>
     *   <li>Decline: PENDING sent by them → DECLINED; DECLINED with them as the requester (so declined by me) → NONE
     *       again, no event.</li>
     *   <li>Cancel: PENDING sent by me → deleted.</li>
     *   <li>Anything else (no row, cancelled, declined by the other side, accepted elsewhere): ALREADY_HANDLED, which
     *       the notice shows as "Already handled" (FR-NT-05).</li>
     * </ul>
     */
    static Step next(Action action, Optional<Pair> row, UUID me) {
        if (row.isEmpty()) {
            return Step.ALREADY_HANDLED;
        }
        Pair pair = row.get();
        boolean mine = pair.requesterId().equals(me);
        boolean pending = FriendStore.PENDING.equals(pair.status());
        return switch (action) {
            case ACCEPT -> {
                if (pending && !mine) {
                    yield Step.ACCEPT;
                }
                yield FriendStore.FRIENDS.equals(pair.status()) ? Step.IS_FRIENDS : Step.ALREADY_HANDLED;
            }
            case DECLINE -> {
                if (pending && !mine) {
                    yield Step.DECLINE;
                }
                yield FriendStore.DECLINED.equals(pair.status()) && !mine ? Step.IS_DECLINED : Step.ALREADY_HANDLED;
            }
            case CANCEL -> pending && mine ? Step.CANCEL : Step.ALREADY_HANDLED;
        };
    }

    private void decline(Pair pair, UUID me, UUID requester) {
        long version = store.toDeclined(pair.id())
                .orElseThrow(() -> new IllegalStateException("the locked pair is no longer PENDING"));
        store.dropPendingSent(requester);
        outbox.add(EventTypes.ENGAGEMENT_FRIEND_REQUEST_DECLINED, pair.id(), version,
                new EngagementFriendRequestDeclined(requester, me));
    }

    private void cancel(Pair pair, UUID me, UUID to) {
        long version = store.deletePending(pair.id())
                .orElseThrow(() -> new IllegalStateException("the locked pair is no longer PENDING"));
        store.dropPendingSent(me);
        outbox.add(EventTypes.ENGAGEMENT_FRIEND_REQUEST_CANCELLED, pair.id(), version + 1,
                new EngagementFriendRequestCancelled(me, to));
    }
}
