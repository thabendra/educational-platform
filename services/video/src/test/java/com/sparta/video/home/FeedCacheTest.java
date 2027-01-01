package com.sparta.video.home;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sparta.video.home.FeedRedis.Got;
import com.sparta.video.home.FeedRedis.State;
import com.sparta.video.home.FeedStore.Card;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** The first page's two layers (VID-13): what each feed_get answer leads to, with Redis played by a fake. */
class FeedCacheTest {

    static final FeedSettings SETTINGS = new FeedSettings(new FeedSettings.Home(12, 12),
            new FeedSettings.Feed(5, 10, 60, 3000, 20, 100));

    /** Answers feed_get from a queue (the last one repeats) and records the writes. */
    static class FakeRedis extends FeedRedis {
        final Deque<Got> answers = new ArrayDeque<>();
        final Deque<Optional<String>> peeks = new ArrayDeque<>();
        final List<String> puts = new ArrayList<>();
        final List<String> released = new ArrayList<>();
        boolean down;
        int evicted;

        FakeRedis() {
            super(null, SETTINGS);
        }

        @Override
        public Got get(String token) {
            if (down) {
                throw new Down(new IllegalStateException("down"));
            }
            return answers.size() > 1 ? answers.poll() : answers.peek();
        }

        @Override
        public void put(String page, String token) {
            puts.add(page);
        }

        @Override
        public void release(String token) {
            released.add(token);
        }

        @Override
        public Optional<String> peek() {
            return peeks.isEmpty() ? Optional.empty() : peeks.poll();
        }

        @Override
        public void evict() {
            evicted++;
        }
    }

    FakeRedis redis;
    SimpleMeterRegistry meters;
    FeedCache cache;
    AtomicInteger builds;

    @BeforeEach
    void setUp() {
        redis = new FakeRedis();
        meters = new SimpleMeterRegistry();
        cache = new FeedCache(redis, SETTINGS, meters);
        builds = new AtomicInteger();
    }

    static LatestPage page(String title) {
        Card card = new Card(UUID.randomUUID(), title, "thumbnails/x/1.jpg", UUID.randomUUID(), "Kim Films", 610, 7,
                Instant.parse("2026-12-01T10:00:00.123456Z"));
        return new LatestPage(List.of(card), "cursor", true, Instant.now());
    }

    Supplier<LatestPage> build(String title) {
        return () -> {
            builds.incrementAndGet();
            return page(title);
        };
    }

    double count(String layer, String result) {
        var counter = meters.find(FeedCache.METRIC).tag("layer", layer).tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void build_thenPut_thenTheL1CopyAnswers() {
        redis.answers.add(new Got(State.BUILD, null));
        LatestPage first = cache.firstPage(build("built"));
        assertThat(first.items().getFirst().title()).isEqualTo("built");
        assertThat(cache.firstPage(build("again"))).isSameAs(first);
        assertThat(builds).hasValue(1);
        assertThat(redis.puts).singleElement().satisfies(json ->
                assertThat(LatestPage.fromJson(json)).isEqualTo(first));
        assertThat(count("db", "build")).isEqualTo(1);
        assertThat(count("l1", "hit")).isEqualTo(1);
    }

    @Test
    void aHitNeedsNoBuild() {
        LatestPage cached = page("cached");
        redis.answers.add(new Got(State.HIT, cached.toJson()));
        assertThat(cache.firstPage(build("built"))).isEqualTo(cached);
        assertThat(builds).hasValue(0);
        assertThat(count("redis", "hit")).isEqualTo(1);
    }

    @Test
    void refresh_answersTheStalePage_andBuildsInTheBackground() throws Exception {
        LatestPage old = page("old");
        redis.answers.add(new Got(State.REFRESH, old.toJson()));
        assertThat(cache.firstPage(build("new"))).isEqualTo(old);
        for (int i = 0; i < 100 && redis.puts.isEmpty(); i++) {
            Thread.sleep(20);
        }
        assertThat(redis.puts).singleElement().satisfies(json ->
                assertThat(LatestPage.fromJson(json).items().getFirst().title()).isEqualTo("new"));
        assertThat(count("redis", "stale")).isEqualTo(1);
    }

    @Test
    void stale_answersThePage_withoutBuilding() {
        LatestPage old = page("old");
        redis.answers.add(new Got(State.STALE, old.toJson()));
        assertThat(cache.firstPage(build("new"))).isEqualTo(old);
        assertThat(builds).hasValue(0);
    }

    @Test
    void wait_takesTheValueOnceItIsThere() {
        LatestPage built = page("by another pod");
        redis.answers.add(new Got(State.WAIT, null));
        redis.peeks.add(Optional.empty());
        redis.peeks.add(Optional.of(built.toJson()));
        assertThat(cache.firstPage(build("mine"))).isEqualTo(built);
        assertThat(builds).hasValue(0);
        assertThat(count("redis", "wait")).isEqualTo(1);
    }

    @Test
    void wait_queriesTheDatabaseAfterWaitMax_withoutWriting() {
        redis.answers.add(new Got(State.WAIT, null));
        long start = System.nanoTime();
        assertThat(cache.firstPage(build("mine")).items().getFirst().title()).isEqualTo("mine");
        assertThat((System.nanoTime() - start) / 1_000_000).isGreaterThanOrEqualTo(100);
        assertThat(redis.puts).as("the builder writes, not the waiter").isEmpty();
        assertThat(count("db", "wait")).isEqualTo(1);
    }

    @Test
    void redisDown_theDatabaseAnswers_onceForAllCallersOfThePod() throws Exception {
        redis.down = true;
        Supplier<LatestPage> slow = () -> {
            builds.incrementAndGet();
            sleep(100);
            return page("db");
        };
        ExecutorService pool = Executors.newFixedThreadPool(50);
        try {
            List<Callable<LatestPage>> calls = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                calls.add(() -> cache.firstPage(slow));
            }
            for (var answer : pool.invokeAll(calls)) {
                assertThat(answer.get().items().getFirst().title()).isEqualTo("db");
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(builds).hasValue(1);
        assertThat(count("db", "fallback")).isEqualTo(1);
    }

    @Test
    void aFailingBuild_freesTheLock_andServesThePodsLastPage() {
        redis.answers.add(new Got(State.BUILD, null));
        LatestPage first = cache.firstPage(build("first"));
        cache.evict();
        assertThat(redis.evicted).isEqualTo(1);
        Supplier<LatestPage> failing = () -> {
            throw new IllegalStateException("database down");
        };
        assertThat(cache.firstPage(failing)).isEqualTo(first);
        assertThat(redis.released).isEmpty();
        assertThat(count("l1", "stale")).isEqualTo(1);

        FeedCache fresh = new FeedCache(redis, SETTINGS, meters);
        assertThatThrownBy(() -> fresh.firstPage(failing)).hasMessage("database down");
        assertThat(redis.released).as("no page to serve: the lock is freed").hasSize(1);
    }

    @Test
    void anUnreadableValue_isAnsweredByTheDatabase() {
        redis.answers.add(new Got(State.HIT, "not a page"));
        assertThat(cache.firstPage(build("db")).items().getFirst().title()).isEqualTo("db");
    }

    @Test
    void thePageSurvivesItsJson() {
        LatestPage page = page("round trip");
        assertThat(LatestPage.fromJson(page.toJson())).isEqualTo(page);
        assertThat(page.toJson()).doesNotContain("\n");
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
