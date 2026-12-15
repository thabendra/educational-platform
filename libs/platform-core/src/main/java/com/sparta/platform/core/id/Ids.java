package com.sparta.platform.core.id;

import java.util.UUID;

import com.github.f4b6a3.uuid.UuidCreator;

/**
 * The one way to make an id in SPARTA (§8.2): a UUIDv7 (RFC 9562), made in the service before the
 * insert, so a row and its outbox event can share it in one transaction. Event ids use it too.
 *
 * <p>The first 48 bits are the Unix time in milliseconds, so ids sort in the order they were made.
 * Inside one millisecond the ids of this process still rise (monotonic), and the 74 other bits come
 * from {@link java.security.SecureRandom}, so the next id cannot be guessed from the last one.
 * If the clock goes back, ids stay unique; their order may then be slightly off.
 */
public final class Ids {

    private Ids() {
    }

    /** A new UUIDv7. Thread-safe. */
    public static UUID newId() {
        return UuidCreator.getTimeOrderedEpoch();
    }
}
