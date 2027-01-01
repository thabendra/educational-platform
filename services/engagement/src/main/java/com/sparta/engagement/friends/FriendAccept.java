package com.sparta.engagement.friends;

import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.sparta.contracts.events.EngagementFriendAccepted;
import com.sparta.contracts.events.EventTypes;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.outbox.Outbox;

/**
 * The accept steps of §5.14 (ENG-04), in the caller's transaction: accepting a request (ENG-04) and a crossed request
 * (ENG-03, FR-FR-08, NFR-DI-04, D206 a), so both end the same way.
 *
 * <ol>
 *   <li>The caller has locked the PENDING pair row FOR UPDATE.</li>
 *   <li>Both people's counters are made where missing and locked in a fixed order, the smaller id first, so two
 *       accepts touching the same people from opposite sides wait instead of deadlocking (ENG-04).</li>
 *   <li>friends + 1 for both, each only below engagement.friends.max (500): either at the limit is FRIEND_LIMIT, and
 *       the exception rolls the whole transaction back (the request stays PENDING).</li>
 *   <li>The requester's pending_sent − 1, then the row FRIENDS with friends_since.</li>
 *   <li>engagement.friend_accepted {from = requester, to = the recipient, toUsername} in the outbox.</li>
 * </ol>
 *
 * <p>The requester's status is not looked at: a suspended customer's request can be accepted (CR-07).
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class FriendAccept {

    private final FriendStore store;
    private final Outbox outbox;
    private final FriendSettings settings;

    public FriendAccept(FriendStore store, Outbox outbox, FriendSettings settings) {
        this.store = store;
        this.outbox = outbox;
        this.settings = settings;
    }

    /** The PENDING request of {@code requesterId} to {@code recipientId}, whose row the caller holds, accepted. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void accept(UUID pairId, UUID requesterId, UUID recipientId) {
        UUID lo = FriendStore.before(requesterId, recipientId) ? requesterId : recipientId;
        UUID hi = lo.equals(requesterId) ? recipientId : requesterId;
        store.addCounters(lo, hi);   // smaller id first here too: two new rows inserted in opposite orders deadlock
        store.lockCounters(lo, hi);
        if (!store.addFriend(requesterId, settings.max()) || !store.addFriend(recipientId, settings.max())) {
            throw new SpartaException(ErrorCode.FRIEND_LIMIT);
        }
        store.dropPendingSent(requesterId);
        long version = store.toFriends(pairId)
                .orElseThrow(() -> new IllegalStateException("the locked pair is no longer PENDING"));
        outbox.add(EventTypes.ENGAGEMENT_FRIEND_ACCEPTED, pairId, version,
                new EngagementFriendAccepted(requesterId, recipientId, store.username(recipientId)));
    }
}
