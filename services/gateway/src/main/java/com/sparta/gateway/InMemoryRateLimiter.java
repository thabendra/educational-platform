package com.sparta.gateway;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.sparta.gateway.RateLimits.Bucket;
import com.sparta.gateway.RateLimits.Decision;

/**
 * The rate limits in this pod's memory (GW-03), while Gateway Redis is unreachable: the same buckets, numbers and
 * sliding window (SlidingWindow, the math of rate_limit.lua), so the replies are the same; only each pod counts on
 * its own (the spec's accepted risk: up to the number of pods times the limit). Like the script it checks every
 * bucket, then counts in all of them or in none (AC-4). A bucket not used for two minutes is dropped.
 */
final class InMemoryRateLimiter {

    /** One bucket's two counters. */
    private static final class Window {
        long minute;
        long previous;
        long current;

        void roll(long now) {
            if (now == minute) {
                return;
            }
            previous = now == minute + 1 ? current : 0;
            current = 0;
            minute = now;
        }
    }

    private final Map<String, Window> windows = new HashMap<>();
    private long sweptMinute = Long.MIN_VALUE;

    /** Checks and, when allowed, counts the request in every bucket (as RedisRateLimiter.check). */
    synchronized Decision check(List<Bucket> buckets, long nowMs) {
        long minute = SlidingWindow.minute(nowMs);
        sweep(minute);
        Window[] used = new Window[buckets.size()];
        boolean allowed = true;
        double longestWait = -1;
        int refusedBy = 0;
        for (int i = 0; i < used.length; i++) {
            Bucket bucket = buckets.get(i);
            Window w = windows.computeIfAbsent(bucket.name(), name -> new Window());
            w.roll(minute);
            used[i] = w;
            if (!SlidingWindow.allows(w.previous, w.current, bucket.limit(), nowMs)) {
                allowed = false;
                double wait = SlidingWindow.waitMs(w.previous, w.current, bucket.limit(), nowMs);
                if (wait > longestWait) {
                    longestWait = wait;
                    refusedBy = i;
                }
            }
        }
        int tight = 0;
        long tightRemaining = -1;
        for (int i = 0; i < used.length; i++) {
            long remaining = SlidingWindow.remaining(used[i].previous, used[i].current, buckets.get(i).limit(), nowMs,
                    allowed);
            if (tightRemaining < 0 || remaining < tightRemaining) {
                tight = i;
                tightRemaining = remaining;
            }
        }
        if (allowed) {
            for (Window w : used) {
                w.current++;
            }
            return new Decision(true, buckets.get(tight).limit(), tightRemaining, 0, tight);
        }
        Bucket full = buckets.get(refusedBy);
        long retry = SlidingWindow.retryAfterSec(used[refusedBy].previous, used[refusedBy].current, full.limit(),
                nowMs);
        return new Decision(false, buckets.get(tight).limit(), tightRemaining, retry, refusedBy);
    }

    /** Once a minute: drops the buckets no request used in this or the last minute. */
    private void sweep(long minute) {
        if (minute == sweptMinute) {
            return;
        }
        windows.values().removeIf(w -> w.minute < minute - 1);
        sweptMinute = minute;
    }

    synchronized int buckets() {
        return windows.size();
    }
}
