package com.sparta.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import com.sparta.gateway.RateLimits.Bucket;
import com.sparta.gateway.RateLimits.Decision;

import org.junit.jupiter.api.Test;

/** The pod's own counting while Gateway Redis is down (GW-03): the same answers as rate_limit.lua. */
class InMemoryRateLimiterTest {

    static final long AT_45_S = 1_000 * SlidingWindow.WINDOW_MS + 45_000;

    final InMemoryRateLimiter memory = new InMemoryRateLimiter();

    @Test
    void theLimitPassesThenTheNextIsRefusedWithRetryAfter() {
        Bucket ip = new Bucket("ip:a", 3);

        assertThat(memory.check(List.of(ip), AT_45_S)).isEqualTo(new Decision(true, 3, 2, 0, 0));
        memory.check(List.of(ip), AT_45_S);
        assertThat(memory.check(List.of(ip), AT_45_S)).isEqualTo(new Decision(true, 3, 0, 0, 0));
        assertThat(memory.check(List.of(ip), AT_45_S)).isEqualTo(new Decision(false, 3, 0, 35, 0));
    }

    @Test
    void aRefusedRequestCountsInNoBucket() {   // AC-4
        Bucket general = new Bucket("ip:a", 60);
        Bucket signup = new Bucket("op:account.startSignup:a", 1);
        memory.check(List.of(general, signup), AT_45_S);

        Decision refused = memory.check(List.of(general, signup), AT_45_S);

        assertThat(refused.allowed()).isFalse();
        assertThat(refused.bucket()).isEqualTo(1);
        assertThat(memory.check(List.of(general), AT_45_S).remaining()).as("only the first request counted")
                .isEqualTo(58);
    }

    @Test
    void exactlyTheLimitPassesInAMinute() {   // AC-6 in one pod: 150 → 100
        Bucket user = new Bucket("u:x", 100);
        long passed = 0;
        for (int i = 0; i < 150; i++) {
            passed += memory.check(List.of(user), AT_45_S + i).allowed() ? 1 : 0;
        }
        assertThat(passed).isEqualTo(100);
    }

    @Test
    void thePreviousMinuteCountsAsInSlidingWindow() {
        Bucket login = new Bucket("op:account.login:a", 20);
        for (int i = 0; i < 20; i++) {
            memory.check(List.of(login), AT_45_S - SlidingWindow.WINDOW_MS);   // 20 in the previous minute
        }

        Decision next = memory.check(List.of(login), AT_45_S);   // 20 × 15/60 = 5, so 5 + 1 ≤ 20

        assertThat(next.allowed()).isTrue();
        assertThat(next.remaining()).isEqualTo(SlidingWindow.remaining(20, 0, 20, AT_45_S, true));
    }

    @Test
    void bucketsUnusedForTwoMinutesAreDropped() {
        memory.check(List.of(new Bucket("ip:old", 5)), AT_45_S);
        memory.check(List.of(new Bucket("ip:new", 5)), AT_45_S + SlidingWindow.WINDOW_MS);
        assertThat(memory.buckets()).isEqualTo(2);

        memory.check(List.of(new Bucket("ip:new", 5)), AT_45_S + 2 * SlidingWindow.WINDOW_MS);

        assertThat(memory.buckets()).isEqualTo(1);
    }
}
