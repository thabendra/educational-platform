package com.sparta.gateway;

/**
 * The rate limits' sliding window (GW-03): over 60 s, made of two one-minute counters, the previous one weighted by
 * the part of it still inside the window. At 45 s into a minute with 40 requests in the previous minute and 8 in this
 * one, the count is 40 × 15/60 + 8 = 18. The same math runs in Gateway Redis (redis/rate_limit.lua) and in the
 * in-memory fallback, so both give the same numbers.
 */
public final class SlidingWindow {

    /** The window: one minute, as every limit is per minute (the route table's generator checks it). */
    public static final long WINDOW_MS = 60_000;

    private SlidingWindow() {
    }

    /** The minute a moment falls in: the counters' key part. */
    public static long minute(long nowMs) {
        return Math.floorDiv(nowMs, WINDOW_MS);
    }

    /** The weighted count at nowMs, from the previous and the current minute's counters. */
    public static double weighted(long previous, long current, long nowMs) {
        return previous * (double) (WINDOW_MS - elapsed(nowMs)) / WINDOW_MS + current;
    }

    /** Whether one more request fits. */
    public static boolean allows(long previous, long current, int limit, long nowMs) {
        return weighted(previous, current, nowMs) + 1 <= limit;
    }

    /** How many more requests fit after this one (counted when allowed), never below 0. */
    public static long remaining(long previous, long current, int limit, long nowMs, boolean counted) {
        return Math.max(0, (long) Math.floor(limit - weighted(previous, current, nowMs) - (counted ? 1 : 0)));
    }

    /** Whole seconds until one more request fits if no other arrives: at least 1 when it doesn't fit now. */
    public static long retryAfterSec(long previous, long current, int limit, long nowMs) {
        if (allows(previous, current, limit, nowMs)) {
            return 0;
        }
        return Math.max(1, (long) Math.ceil(waitMs(previous, current, limit, nowMs) / 1000));
    }

    /** Milliseconds until one more request fits if no other arrives (as rate_limit.lua's wait_ms). */
    public static double waitMs(long previous, long current, int limit, long nowMs) {
        long left = WINDOW_MS - elapsed(nowMs);
        long room = limit - 1 - current;
        if (room >= 0) {
            return previous <= 0 ? 0 : Math.max(0, left - room * (double) WINDOW_MS / previous);
        }
        return left + WINDOW_MS * (1 - (limit - 1) / (double) current);   // into the next minute
    }

    private static long elapsed(long nowMs) {
        return Math.floorMod(nowMs, WINDOW_MS);
    }
}
