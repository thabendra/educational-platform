package com.sparta.engagement.subscriptions;

import java.util.List;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.sparta.engagement.subscriptions.SubscriptionStore.State;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

/**
 * Subscribe and unsubscribe (ENG-07, §5.13 Flow 15, FR-SB-02 to 04, FR-SB-06, FR-WT-14): set a state, never toggle.
 * The row, my counter, the channel's counter and its dirty mark change in one transaction, and only when the row
 * really changed; a repeat changes nothing and answers the state.
 *
 * <ul>
 *   <li>Subscribe: the channel is a VENDOR in user_copy, ACTIVE or SUSPENDED, else NOT_FOUND (removed vendors,
 *       customers, unknown ids). At engagement.subscriptions.max (1,000) a new one is SUBSCRIPTION_LIMIT, rolled back
 *       whole; a repeat at the limit is not.</li>
 *   <li>Unsubscribe: no channel check (D226 a), so a removed vendor's row can always go; not subscribed answers the
 *       state.</li>
 * </ul>
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class Subscriptions {

    /** The state after the call, and whether it changed anything. */
    public record Result(State state, boolean changed) {
    }

    private final SubscriptionStore store;
    private final int max;

    public Subscriptions(SubscriptionStore store, SubscriptionSettings settings) {
        this.store = store;
        this.max = settings.max();
    }

    @Transactional
    public Result subscribe(UUID me, UUID channelId) {
        if (!store.channel(channelId)) {
            throw new SpartaException(ErrorCode.NOT_FOUND);
        }
        if (!store.insert(me, channelId)) {
            return new Result(new State(channelId, true, store.count(channelId)), false);
        }
        if (!store.addSubscription(me, max)) {
            throw new SpartaException(ErrorCode.SUBSCRIPTION_LIMIT);   // rolls the row back
        }
        return new Result(new State(channelId, true, store.channelUp(channelId)), true);
    }

    @Transactional
    public Result unsubscribe(UUID me, UUID channelId) {
        if (!store.delete(me, channelId)) {
            return new Result(new State(channelId, false, store.count(channelId)), false);
        }
        store.dropSubscription(me);
        return new Result(new State(channelId, false, store.channelDown(channelId)), true);
    }

    /** The states for the viewer, one per id in its order; viewer null for a caller who is not a customer. */
    @Transactional(readOnly = true)
    public List<State> states(UUID viewer, List<UUID> channelIds) {
        return channelIds.isEmpty() ? List.of() : store.states(viewer, channelIds);
    }
}
