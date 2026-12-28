package com.sparta.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeoutException;

import com.sparta.gateway.RateLimits.Bucket;
import com.sparta.gateway.RateLimits.Decision;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import reactor.core.publisher.Mono;

/** Redis when it answers, else memory; the breaker, the gauge, the WARN and the warm-up (GW-03, NFR-RE-05). */
@ExtendWith(OutputCaptureExtension.class)
class ResilientRateLimiterTest {

    static final long NOW = 1_000 * SlidingWindow.WINDOW_MS + 10_000;
    static final List<Bucket> BUCKETS = List.of(new Bucket("u:x", 2));
    static final Decision FROM_REDIS = new Decision(true, 2, 1, 0, 0);

    final RedisRateLimiter redis = mock(RedisRateLimiter.class);
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final ResilientRateLimiter limiter = new ResilientRateLimiter(redis, meters, Duration.ofMillis(300));

    double gauge() {
        return meters.get(ResilientRateLimiter.FALLBACK_GAUGE).gauge().value();
    }

    void redisFails() {
        when(redis.check(anyList(), anyLong())).thenReturn(Mono.error(new TimeoutException("50 ms")));
    }

    @Test
    void redisDecidesWhileItAnswers() {
        when(redis.check(anyList(), anyLong())).thenReturn(Mono.just(FROM_REDIS));

        assertThat(limiter.check(BUCKETS, NOW).block()).isEqualTo(FROM_REDIS);
        assertThat(gauge()).isZero();
    }

    @Test
    void whenRedisFailsMemoryDecidesWithTheSameNumbersAndTheLimitsStayOn() {
        redisFails();

        assertThat(limiter.check(BUCKETS, NOW).block().allowed()).isTrue();
        assertThat(limiter.check(BUCKETS, NOW).block().allowed()).isTrue();
        assertThat(limiter.check(BUCKETS, NOW).block().allowed()).as("never unlimited").isFalse();
        assertThat(gauge()).isEqualTo(1);
    }

    @Test
    void afterFiveFailuresInARowRedisIsNotTriedThenTriedAgainAndTheGaugeGoesBack() throws Exception {
        redisFails();
        for (int i = 0; i < 5; i++) {
            limiter.check(BUCKETS, NOW).block();
        }
        assertThat(limiter.state()).isEqualTo(CircuitBreaker.State.OPEN);

        limiter.check(BUCKETS, NOW).block();
        verify(redis, times(5)).check(anyList(), anyLong());   // open: memory only, no 50 ms wait

        Thread.sleep(400);   // past the open time (300 ms here, 30 s in the gateway)
        when(redis.check(anyList(), anyLong())).thenReturn(Mono.just(FROM_REDIS));
        assertThat(limiter.check(BUCKETS, NOW).block()).isEqualTo(FROM_REDIS);
        assertThat(limiter.state()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(gauge()).isZero();
    }

    @Test
    void theFallbackWarnsAtMostOnceAMinute(CapturedOutput output) {
        redisFails();
        for (int i = 0; i < 20; i++) {
            limiter.check(BUCKETS, NOW + i).block();
        }
        limiter.check(BUCKETS, NOW + SlidingWindow.WINDOW_MS).block();   // the next minute

        assertThat(output.getAll().lines().filter(l -> l.contains("\"gateway.rate_limit_fallback\""))).hasSize(2);
    }

    @Test
    void theWarmUpCallsRedisAndAFailureOnlyWarns(CapturedOutput output) {
        when(redis.warmUp(any())).thenReturn(Mono.error(new TimeoutException("cold")));

        limiter.run(null);

        verify(redis).warmUp(ResilientRateLimiter.WARM_UP_WAIT);
        assertThat(output.getAll()).contains("gateway.rate_limit_warm_up_failed");
    }
}
