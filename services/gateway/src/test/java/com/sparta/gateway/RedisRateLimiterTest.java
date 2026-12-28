package com.sparta.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeoutException;

import com.sparta.gateway.RateLimits.Bucket;
import com.sparta.gateway.RateLimits.Decision;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

/**
 * The real redis/rate_limit.lua in a real Redis (GW-03): the counts, AC-3's exact limit under a burst, AC-4's
 * "a refused request counts nothing", the 120 s keys, and the same numbers as SlidingWindow.
 */
@Testcontainers
class RedisRateLimiterTest {

    @Container
    static GenericContainer<?> redisContainer = new GenericContainer<>("redis:7.4.12-alpine").withExposedPorts(6379);

    static LettuceConnectionFactory connections;
    static ReactiveStringRedisTemplate redis;
    static RedisRateLimiter limiter;

    static final long AT_45_S = 1_000 * SlidingWindow.WINDOW_MS + 45_000;

    @BeforeAll
    static void connect() {
        connections = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(redisContainer.getHost(), redisContainer.getMappedPort(6379)));
        connections.afterPropertiesSet();
        redis = new ReactiveStringRedisTemplate(connections);
        limiter = new RedisRateLimiter(redis, 50);
        // A cold JVM's first call (the connection, the script's first load) takes longer than 50 ms: then the
        // in-memory fallback decides (step 4). The tests time warm calls.
        new RedisRateLimiter(redis, 10_000).check(List.of(new Bucket(unique("warm-up"), 1)), AT_45_S)
                .block(Duration.ofSeconds(10));
    }

    @AfterAll
    static void disconnect() {
        connections.destroy();
    }

    static String unique(String kind) {
        return kind + ":" + UUID.randomUUID();
    }

    Decision check(long nowMs, Bucket... buckets) {
        return limiter.check(List.of(buckets), nowMs).block(Duration.ofSeconds(5));
    }

    @Test
    void theLimitPassesThenTheNextIsRefusedWithRetryAfter() {
        Bucket ip = new Bucket(unique("ip"), 3);

        assertThat(check(AT_45_S, ip)).isEqualTo(new Decision(true, 3, 2, 0, 0));
        assertThat(check(AT_45_S, ip)).isEqualTo(new Decision(true, 3, 1, 0, 0));
        assertThat(check(AT_45_S, ip)).isEqualTo(new Decision(true, 3, 0, 0, 0));
        Decision refused = check(AT_45_S, ip);

        assertThat(refused.allowed()).isFalse();
        assertThat(refused.retryAfterSec()).isEqualTo(SlidingWindow.retryAfterSec(0, 3, 3, AT_45_S)).isEqualTo(35);
    }

    @Test
    void aRefusedRequestCountsInNoBucket() {   // AC-4
        Bucket general = new Bucket(unique("ip"), 60);
        Bucket signup = new Bucket(unique("op:account.startSignup"), 1);
        check(AT_45_S, general, signup);

        Decision refused = check(AT_45_S, general, signup);

        assertThat(refused.allowed()).isFalse();
        assertThat(refused.bucket()).as("the sign-up bucket refused").isEqualTo(1);
        assertThat(counter(general, AT_45_S)).isEqualTo("1");
        assertThat(counter(signup, AT_45_S)).isEqualTo("1");
    }

    @Test
    void theTightestBucketGivesTheLimitAndRemaining() {
        Bucket general = new Bucket(unique("ip"), 60);
        Bucket signup = new Bucket(unique("op:account.startSignup"), 10);

        assertThat(check(AT_45_S, general, signup)).isEqualTo(new Decision(true, 10, 9, 0, 1));
    }

    @Test
    void retryAfterIsTheLargestWaitOfTheFullBuckets() {
        Bucket a = new Bucket(unique("ip"), 1);
        Bucket b = new Bucket(unique("u"), 2);
        set(a, AT_45_S, 1);
        set(b, AT_45_S, 2);

        Decision refused = check(AT_45_S, a, b);

        assertThat(refused.retryAfterSec())
                .isEqualTo(Math.max(SlidingWindow.retryAfterSec(0, 1, 1, AT_45_S),
                        SlidingWindow.retryAfterSec(0, 2, 2, AT_45_S)))
                .isEqualTo(75);
        assertThat(refused.bucket()).as("the full bucket with the longest wait decides").isZero();
    }

    @Test
    void thePreviousMinuteCountsAsInSlidingWindow() {   // 40 before, 8 now, 45 s in: 18, limit 20
        Bucket login = new Bucket(unique("op:account.login"), 20);
        set(login, AT_45_S - SlidingWindow.WINDOW_MS, 40);
        set(login, AT_45_S, 8);

        Decision d = check(AT_45_S, login);

        assertThat(d.allowed()).isEqualTo(SlidingWindow.allows(40, 8, 20, AT_45_S)).isTrue();
        assertThat(d.remaining()).isEqualTo(SlidingWindow.remaining(40, 8, 20, AT_45_S, true)).isEqualTo(1);
        assertThat(check(AT_45_S, login).allowed()).isEqualTo(SlidingWindow.allows(40, 9, 20, AT_45_S)).isTrue();
        assertThat(check(AT_45_S, login).allowed()).isEqualTo(SlidingWindow.allows(40, 10, 20, AT_45_S)).isFalse();
    }

    @Test
    void theInMemoryFallbackAnswersExactlyAsTheScript() {   // the same replies during an outage
        Bucket general = new Bucket(unique("ip"), 6);
        Bucket signup = new Bucket(unique("op:account.startSignup"), 4);
        InMemoryRateLimiter memory = new InMemoryRateLimiter();
        long before = AT_45_S - SlidingWindow.WINDOW_MS;
        for (int i = 0; i < 3; i++) {   // the same history in the previous minute
            check(before, general, signup);
            memory.check(List.of(general, signup), before);
        }

        for (int i = 0; i < 8; i++) {
            long now = AT_45_S + i * 1_000;
            assertThat(memory.check(List.of(general, signup), now)).as("request %d", i)
                    .isEqualTo(check(now, general, signup));
        }
    }

    @Test
    void theWarmUpLoadsTheScriptAndCountsNothing() {
        assertThat(limiter.warmUp(Duration.ofSeconds(5)).block(Duration.ofSeconds(6)).allowed()).isTrue();
    }

    @Test
    void underABurstExactlyTheLimitPasses() {   // AC-3: 30 at the same moment, limit 20
        Bucket login = new Bucket(unique("op:account.login"), 20);

        List<Decision> all = Flux.range(0, 30)
                .flatMap(i -> limiter.check(List.of(login), AT_45_S).subscribeOn(Schedulers.parallel()), 30)
                .collectList().block(Duration.ofSeconds(10));

        assertThat(all).hasSize(30);
        assertThat(all.stream().filter(Decision::allowed)).hasSize(20);
        assertThat(counter(login, AT_45_S)).isEqualTo("20");
    }

    @Test
    void everyCounterLives120Seconds() {
        Bucket ip = new Bucket(unique("ip"), 5);
        check(AT_45_S, ip);

        Long ttlMs = redis.getExpire(RedisRateLimiter.key(ip, SlidingWindow.minute(AT_45_S)))
                .map(Duration::toMillis).block();
        assertThat(ttlMs).isBetween(110_000L, 120_000L);
    }

    @Test
    void aRedisThatDoesNotAnswerFailsWithinTheTimeout() {   // then the in-memory fallback decides (step 4)
        Bucket ip = new Bucket(unique("ip"), 5);
        check(AT_45_S, ip);   // connected, so only the call is timed
        var docker = DockerClientFactory.instance().client();
        docker.pauseContainerCmd(redisContainer.getContainerId()).exec();
        try {
            long start = System.nanoTime();
            assertThatThrownBy(() -> limiter.check(List.of(ip), AT_45_S).block(Duration.ofSeconds(5)))
                    .hasCauseInstanceOf(TimeoutException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - start).toMillis()).isLessThan(1_000);
        } finally {
            docker.unpauseContainerCmd(redisContainer.getContainerId()).exec();
        }
    }

    @Test
    void aRequestWithNoBucketIsAMistake() {
        assertThatThrownBy(() -> limiter.check(new ArrayList<>(), AT_45_S).block(Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static String counter(Bucket bucket, long nowMs) {
        return redis.opsForValue().get(RedisRateLimiter.key(bucket, SlidingWindow.minute(nowMs))).block();
    }

    private static void set(Bucket bucket, long nowMs, int count) {
        redis.opsForValue().set(RedisRateLimiter.key(bucket, SlidingWindow.minute(nowMs)), Integer.toString(count))
                .block();
    }
}
