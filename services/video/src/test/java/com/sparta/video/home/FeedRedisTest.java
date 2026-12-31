package com.sparta.video.home;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.sparta.video.TestRedis;
import com.sparta.video.home.FeedRedis.State;

/** The real feed_get, feed_put and release scripts on Redis (VID-13, §6.2), and the 50 ms limit with its breaker. */
@Testcontainers
class FeedRedisTest {

    @Container
    static GenericContainer<?> container = TestRedis.create();

    static StringRedisTemplate redis;
    /** Fresh for 1 s, kept 3 s: the stale case in a short test. */
    static final FeedSettings SETTINGS = new FeedSettings(new FeedSettings.Home(12, 12),
            new FeedSettings.Feed(5, 1, 3, 3000, 50, 500));

    FeedRedis feed;

    @BeforeAll
    static void connect() {
        redis = TestRedis.template(container);
        // A cold start (connection, scripts, classes) can pass 50 ms; a pod would answer from the database then.
        java.util.List<String> keys = java.util.List.of("warm:v", "warm:l");
        redis.execute(FeedRedis.FEED_GET, keys, "t", "1000", "0");
        redis.execute(FeedRedis.FEED_PUT, keys, "v", "1000", "t");
        redis.execute(FeedRedis.RELEASE, java.util.List.of("warm:l"), "t");
        FeedRedis warm = new FeedRedis(redis, SETTINGS);
        for (int i = 0; i < 20; i++) {
            try {
                warm.peek();
                break;
            } catch (FeedRedis.Down e) {
                // still warming
            }
        }
        warm.close();
    }

    @BeforeEach
    void empty() {
        redis.delete(java.util.List.of(FeedRedis.VALUE, FeedRedis.LOCK));
        feed = new FeedRedis(redis, SETTINGS);
        redis.opsForValue().get("warm-up");   // the first connection can take longer than 50 ms
    }

    @Test
    void noValue_oneCallerBuilds_theOthersWait_thenItIsAHit() {
        assertThat(feed.get("a").state()).isEqualTo(State.BUILD);
        assertThat(redis.opsForValue().get(FeedRedis.LOCK)).isEqualTo("a");
        assertThat(redis.getExpire(FeedRedis.LOCK)).isBetween(1L, 3L);
        assertThat(feed.get("b").state()).isEqualTo(State.WAIT);
        assertThat(feed.peek()).isEmpty();

        feed.put("{\"page\":1}", "a");
        assertThat(redis.hasKey(FeedRedis.LOCK)).as("the builder freed its lock").isFalse();
        assertThat(redis.getExpire(FeedRedis.VALUE)).isBetween(2L, 3L);
        FeedRedis.Got hit = feed.get("c");
        assertThat(hit.state()).isEqualTo(State.HIT);
        assertThat(hit.value()).isEqualTo("{\"page\":1}");
        assertThat(feed.peek()).contains("{\"page\":1}");
    }

    @Test
    void anOlderValueIsStale_oneCallerRefreshesIt() throws Exception {
        feed.put("old", "nobody");
        Thread.sleep(1200);
        FeedRedis.Got refresh = feed.get("a");
        assertThat(refresh.state()).isEqualTo(State.REFRESH);
        assertThat(refresh.value()).isEqualTo("old");
        FeedRedis.Got stale = feed.get("b");
        assertThat(stale.state()).as("the lock is taken").isEqualTo(State.STALE);
        assertThat(stale.value()).isEqualTo("old");
        feed.put("new", "a");
        assertThat(feed.get("c").state()).isEqualTo(State.HIT);
    }

    @Test
    void onlyTheLocksOwnerFreesIt() {
        assertThat(feed.get("a").state()).isEqualTo(State.BUILD);
        feed.put("late", "b");   // a builder whose lock ran out: it writes, but a's lock stays
        assertThat(redis.opsForValue().get(FeedRedis.LOCK)).isEqualTo("a");
        feed.release("b");
        assertThat(redis.opsForValue().get(FeedRedis.LOCK)).isEqualTo("a");
        feed.release("a");
        assertThat(redis.hasKey(FeedRedis.LOCK)).isFalse();
    }

    @Test
    void evictDropsTheValue() {
        feed.put("page", "a");
        feed.evict();
        assertThat(feed.get("b").state()).isEqualTo(State.BUILD);
    }

    @Test
    void aSlowRedisIsDownAfter50ms() throws Exception {
        redis.execute((RedisCallback<Object>) c -> c.execute("CLIENT", bytes("PAUSE"), bytes("400")));
        long start = System.nanoTime();
        try {
            assertThatThrownBy(() -> feed.peek()).isInstanceOf(FeedRedis.Down.class);
            assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(300);
        } finally {
            Thread.sleep(500);   // the pause ends before the next test
            redis.opsForValue().get("after-the-pause");
        }
    }

    @Test
    void fiveFailuresInARowOpenTheBreaker() {
        RedisStandaloneConfiguration closed = new RedisStandaloneConfiguration("localhost", 1);
        LettuceConnectionFactory factory = new LettuceConnectionFactory(closed);
        factory.afterPropertiesSet();
        FeedRedis down = new FeedRedis(new StringRedisTemplate(factory), SETTINGS);
        try {
            down.warm();   // a Redis that isn't there: a WARN, no error, and the breaker untouched
            for (int i = 0; i < FeedRedis.BREAKER_IN_A_ROW; i++) {
                assertThatThrownBy(() -> down.get("a")).isInstanceOf(FeedRedis.Down.class).hasCauseInstanceOf(
                        Exception.class);
            }
            assertThatThrownBy(() -> down.get("a")).as("open: no call at all").isInstanceOf(FeedRedis.Down.class)
                    .hasNoCause();
        } finally {
            down.close();
            factory.destroy();
        }
    }

    @Test
    void anAnswerIsItsStateAndTheValueAfterTheFirstLine() {
        assertThat(FeedRedis.parse("HIT\n{\"a\":\"x\\ny\"}").value()).isEqualTo("{\"a\":\"x\\ny\"}");
        assertThat(FeedRedis.parse("WAIT")).isEqualTo(new FeedRedis.Got(State.WAIT, null));
    }

    static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
