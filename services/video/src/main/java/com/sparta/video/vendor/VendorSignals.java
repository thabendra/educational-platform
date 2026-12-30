package com.sparta.video.vendor;

import java.util.UUID;

/**
 * What later specs hook into (VID-01, decision D118 a): {@link VendorCopyListener} publishes these with Spring's
 * ApplicationEventPublisher inside the event's transaction, only when the copy changed (a late or repeated event sends
 * nothing). One queue and type has one handler, so this is how VID-06, VID-13 and VID-18 react to the same events.
 * The listener picks its phase:
 * <ul>
 *   <li>{@link Renamed}: {@code @TransactionalEventListener} (AFTER_COMMIT), VID-13 drops the vendor's feed key;
 *       a lost one only delays a cache refresh.</li>
 *   <li>{@link Suspended}, {@link Removed}: {@code @TransactionalEventListener(phase = BEFORE_COMMIT)}, VID-06 ends
 *       the vendor's upload, VID-18 writes its delete jobs: saved in the same transaction as the copy, so a failure
 *       rolls both back and the event comes again (NFR-RE-07).</li>
 * </ul>
 */
public final class VendorSignals {

    /** The channel name changed. */
    public record Renamed(UUID vendorId) {
    }

    /** The vendor was suspended (their videos stay, E-4). */
    public record Suspended(UUID vendorId) {
    }

    /** The vendor was removed: the copy's status is DELETED. */
    public record Removed(UUID vendorId) {
    }

    private VendorSignals() {
    }
}
