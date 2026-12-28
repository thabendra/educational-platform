package com.sparta.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import org.junit.jupiter.api.Test;

/** The sliding window's math (GW-03): the same numbers as redis/rate_limit.lua (RedisRateLimiterTest compares). */
class SlidingWindowTest {

    static final long MINUTE = 1_000 * SlidingWindow.WINDOW_MS;   // the start of some minute
    static final long AT_45_S = MINUTE + 45_000;

    @Test
    void thePreviousMinuteCountsForThePartStillInsideTheWindow() {
        assertThat(SlidingWindow.weighted(40, 8, MINUTE)).isEqualTo(48.0);          // 0 s in: all of it
        assertThat(SlidingWindow.weighted(40, 8, AT_45_S)).isEqualTo(18.0);         // 45 s in: a quarter
        assertThat(SlidingWindow.weighted(40, 8, MINUTE + 59_999)).isCloseTo(8.0, within(0.001));
    }

    @Test
    void oneMoreFitsWhileTheWeightedCountPlusOneIsAtMostTheLimit() {
        assertThat(SlidingWindow.allows(40, 8, 20, AT_45_S)).isTrue();    // 18 + 1 ≤ 20
        assertThat(SlidingWindow.allows(40, 11, 20, AT_45_S)).isFalse();  // 21 + 1 > 20
        assertThat(SlidingWindow.allows(0, 19, 20, AT_45_S)).isTrue();
        assertThat(SlidingWindow.allows(0, 20, 20, AT_45_S)).isFalse();
    }

    @Test
    void aBurstAtTheMinuteBoundaryIsRefused() {   // 20 at :59, then at :00 the previous minute still counts in full
        assertThat(SlidingWindow.allows(20, 0, 20, MINUTE + SlidingWindow.WINDOW_MS)).isFalse();
    }

    @Test
    void remainingIsAfterThisRequestAndNeverBelowZero() {
        assertThat(SlidingWindow.remaining(0, 0, 10, AT_45_S, true)).isEqualTo(9);
        assertThat(SlidingWindow.remaining(0, 9, 10, AT_45_S, true)).isZero();
        assertThat(SlidingWindow.remaining(0, 12, 10, AT_45_S, false)).isZero();
        assertThat(SlidingWindow.remaining(40, 8, 20, AT_45_S, true)).isEqualTo(1);   // 20 − 18 − 1
    }

    @Test
    void retryAfterIsZeroWhenItFits() {
        assertThat(SlidingWindow.retryAfterSec(0, 3, 10, AT_45_S)).isZero();
    }

    @Test
    void retryAfterWaitsForThePreviousMinuteToFadeEnough() {
        // 45 s in, 40 before, 11 now, limit 20: room 8 → the old part must fall to 8, i.e. 12 s before the minute
        // ends → 15 − 12 = 3 s.
        assertThat(SlidingWindow.retryAfterSec(40, 11, 20, AT_45_S)).isEqualTo(3);
    }

    @Test
    void retryAfterGoesIntoTheNextMinuteWhenThisMinuteAloneIsFull() {
        // 45 s in, limit 10 used up now: 15 s left, then this minute (10) must fade to 9: 6 s → 21 s.
        assertThat(SlidingWindow.retryAfterSec(0, 10, 10, AT_45_S)).isEqualTo(21);
        // Limit 1: it fades to 0 only at the end of the next minute.
        assertThat(SlidingWindow.retryAfterSec(0, 1, 1, AT_45_S)).isEqualTo(75);
    }

    @Test
    void theMinuteIsTheKeyPart() {
        assertThat(SlidingWindow.minute(AT_45_S)).isEqualTo(1_000);
        assertThat(SlidingWindow.minute(MINUTE - 1)).isEqualTo(999);
    }
}
