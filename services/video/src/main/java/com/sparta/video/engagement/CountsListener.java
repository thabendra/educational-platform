package com.sparta.video.engagement;

import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.sparta.contracts.events.EngagementCounts;
import com.sparta.contracts.events.Envelope;
import com.sparta.platform.copy.Copies;
import com.sparta.platform.listener.SpartaListener;
import com.sparta.video.vendor.VendorCopy;

/**
 * Like and subscriber counts from Engagement (VID-19, §5.13, NFR-DI-03): engagement.counts on
 * sparta-video--engagement-events carries totals (not +1) with the counter row's version as aggregateVersion.
 *
 * <ul>
 *   <li>VIDEO: videos.like_count ({@link CountsStore}); a DELETED or unknown video is ignored.</li>
 *   <li>CHANNEL: the subscribers group of vendor_copy through {@code Copies}; a vendor not copied yet gets a row with
 *       only that group (PLT-06), its status NULL, so no list shows it until Account's events come.</li>
 * </ul>
 *
 * <p>The version written is Engagement's plus 1, as for every copy (D180 a): a counter never changed may be at 0,
 * which copies don't accept, and adding 1 everywhere keeps the order. Only a newer version writes, so a late or
 * repeated total changes nothing: no dedupe table. A negative total is refused, so the message ends in the DLQ after
 * 5 tries (D182 a); an item type added after this code was built (UNKNOWN) is skipped.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
class CountsListener {

    static final String QUEUE = "sparta-video--engagement-events";
    static final String SUBSCRIBERS = "subscribers";

    private static final Logger log = LoggerFactory.getLogger(CountsListener.class);

    private final CountsStore store;
    private final Copies copies;

    CountsListener(CountsStore store, Copies copies) {
        this.store = store;
        this.copies = copies;
    }

    @SpartaListener(queue = QUEUE, type = "engagement.counts", dedupe = false)
    void onCounts(Envelope<EngagementCounts> envelope) {
        EngagementCounts counts = envelope.payload();
        long version = VendorCopy.version(envelope.aggregateVersion());
        switch (counts.itemType()) {
            case VIDEO -> store.likes(counts.itemId(), total("likes", counts.likes()), version);
            case CHANNEL -> copies.apply(VendorCopy.VENDOR_COPY, SUBSCRIBERS, counts.itemId(),
                    Map.of(SUBSCRIBERS, Math.toIntExact(total(SUBSCRIBERS, counts.subscribers()))), version,
                    envelope.occurredAt());
            case UNKNOWN -> log.atDebug().addKeyValue("itemId", counts.itemId())
                    .log("engagement.counts for an item type this code doesn't know: skipped");
        }
    }

    /** A count is never negative (the contract, the columns' CHECK). */
    private static long total(String field, long value) {
        if (value < 0) {
            throw new IllegalArgumentException("engagement.counts: " + field + " is negative");
        }
        return value;
    }
}
