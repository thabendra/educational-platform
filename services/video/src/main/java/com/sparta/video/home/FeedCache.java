package com.sparta.video.home;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import io.micrometer.core.instrument.MeterRegistry;
import tools.jackson.core.JacksonException;

/**
 * The first Latest page, cached in two layers (VID-13, §5.11, §6.5, NFR-PE-01):
 *
 * <pre>
 * L1 Caffeine (l1-cache-sec, per pod; one load at a time per pod)
 *   └─ miss → feed_get: HIT → the value · STALE → the value · REFRESH → the value, rebuilt in the background
 *             BUILD → the database, then feed_put · WAIT → poll every wait-poll-ms up to wait-max-ms, then the database
 *   Video Redis down (50 ms, breaker) → the database (still one load per pod per l1-cache-sec)
 * </pre>
 *
 * A failing database serves the last page this pod built while it is younger than redis-keep-sec, else the error
 * goes up (UNAVAILABLE). Metric {@code video_feed_cache_total{layer=l1|redis|db, result=hit|stale|build|wait|fallback}}.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class FeedCache implements AutoCloseable {

    static final String METRIC = "video.feed.cache";
    private static final String FIRST = "p1";
    private static final Logger log = LoggerFactory.getLogger(FeedCache.class);

    private final FeedRedis redis;
    private final FeedSettings.Feed settings;
    private final MeterRegistry meters;
    private final Cache<String, LatestPage> pages;
    private final ExecutorService refreshes = Executors.newVirtualThreadPerTaskExecutor();
    private volatile LatestPage lastBuilt;

    public FeedCache(FeedRedis redis, FeedSettings settings, MeterRegistry meters) {
        this.redis = redis;
        this.settings = settings.feed();
        this.meters = meters;
        this.pages = Caffeine.newBuilder().expireAfterWrite(Duration.ofSeconds(this.settings.l1CacheSec()))
                .maximumSize(1).build();
    }

    /** The first page: from a cache, or {@code build} (the database) when none has it. */
    public LatestPage firstPage(Supplier<LatestPage> build) {
        LatestPage cached = pages.getIfPresent(FIRST);
        if (cached != null) {
            count("l1", "hit");
            return cached;
        }
        return pages.get(FIRST, key -> load(build));
    }

    /** After a publish, delete or rename: Redis drops the page; this pod's copy too (others keep theirs ≤ 5 s). */
    public void evict() {
        pages.invalidate(FIRST);
        try {
            redis.evict();
        } catch (FeedRedis.Down e) {
            warn("feed.evict_failed", e);
        }
    }

    private LatestPage load(Supplier<LatestPage> build) {
        String token = UUID.randomUUID().toString();
        FeedRedis.Got got;
        try {
            got = redis.get(token);
        } catch (FeedRedis.Down e) {
            count("db", "fallback");
            return built(build);
        }
        return switch (got.state()) {
            case HIT -> {
                count("redis", "hit");
                yield decoded(got.value(), build);
            }
            case STALE -> {
                count("redis", "stale");
                yield decoded(got.value(), build);
            }
            case REFRESH -> {
                count("redis", "stale");
                refreshes.execute(() -> refresh(build, token));
                yield decoded(got.value(), build);
            }
            case BUILD -> buildAndPut(build, token);
            case WAIT -> waitFor(build);
        };
    }

    private LatestPage buildAndPut(Supplier<LatestPage> build, String token) {
        count("db", "build");
        LatestPage page;
        try {
            page = built(build);
        } catch (RuntimeException e) {
            quietly(() -> redis.release(token));
            throw e;
        }
        quietly(() -> redis.put(page.toJson(), token));
        return page;
    }

    private void refresh(Supplier<LatestPage> build, String token) {
        try {
            buildAndPut(build, token);
        } catch (RuntimeException e) {   // the stale page stays; the lock is freed, the next caller tries again
            warn("feed.refresh_failed", e);
        }
    }

    private LatestPage waitFor(Supplier<LatestPage> build) {
        long deadline = System.nanoTime() + Duration.ofMillis(settings.waitMaxMs()).toNanos();
        while (System.nanoTime() < deadline) {
            try {
                Thread.sleep(settings.waitPollMs());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            Optional<String> value;
            try {
                value = redis.peek();
            } catch (FeedRedis.Down e) {
                break;
            }
            if (value.isPresent()) {
                count("redis", "wait");
                return decoded(value.get(), build);
            }
        }
        count("db", "wait");
        return built(build);
    }

    private LatestPage decoded(String json, Supplier<LatestPage> build) {
        try {
            return LatestPage.fromJson(json);
        } catch (JacksonException e) {   // not a page (an older format): the database answers, the next build fixes it
            warn("feed.value_unreadable", e);
            return built(build);
        }
    }

    private LatestPage built(Supplier<LatestPage> build) {
        try {
            LatestPage page = build.get();
            lastBuilt = page;
            return page;
        } catch (RuntimeException e) {
            LatestPage last = lastBuilt;
            if (last != null && last.builtAt().isAfter(Instant.now().minusSeconds(settings.redisKeepSec()))) {
                count("l1", "stale");
                warn("feed.build_failed", e);
                return last;
            }
            throw e;
        }
    }

    private void quietly(Runnable redisCall) {
        try {
            redisCall.run();
        } catch (FeedRedis.Down e) {
            warn("feed.redis_write_failed", e);
        }
    }

    private void count(String layer, String result) {
        meters.counter(METRIC, "layer", layer, "result", result).increment();
    }

    private static void warn(String event, RuntimeException e) {
        Throwable cause = e.getCause() == null ? e : e.getCause();
        log.atWarn().addKeyValue("event", event).addKeyValue("error", cause.getClass().getSimpleName()).log(event);
    }

    @Override
    public void close() {
        refreshes.shutdownNow();
    }
}
