package com.sparta.video.home;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The home feed settings (VID-13, §5.11), defaults in contracts/config/config-catalogue.yaml.
 *
 * @param home cards per Latest page (video.home.page-size, 12, FR-HF-03; a caller may ask up to 24) and the most
 *             cards of From your subscriptions (video.home.subscriptions-max, 12, FR-HF-02)
 * @param feed the first page's cache: Caffeine per pod, then Video Redis (fresh, then kept), the build lock and the
 *             wait of the other callers
 */
@ConfigurationProperties("sparta.video")
public record FeedSettings(Home home, Feed feed) {

    /** The most cards a caller may ask for one page (D165 a). */
    public static final int MAX_FIRST = 24;

    public FeedSettings {
        if (home == null || feed == null) {
            throw new IllegalArgumentException("sparta.video.home and sparta.video.feed must be set");
        }
    }

    public record Home(Integer pageSize, Integer subscriptionsMax) {
        public Home {
            if (pageSize == null || pageSize < 1 || pageSize > MAX_FIRST) {
                throw new IllegalArgumentException("sparta.video.home.page-size must be 1 to " + MAX_FIRST);
            }
            if (subscriptionsMax == null || subscriptionsMax < 1 || subscriptionsMax > MAX_FIRST) {
                throw new IllegalArgumentException("sparta.video.home.subscriptions-max must be 1 to " + MAX_FIRST);
            }
        }
    }

    public record Feed(Integer l1CacheSec, Integer redisFreshSec, Integer redisKeepSec, Integer lockTtlMs,
            Integer waitPollMs, Integer waitMaxMs) {
        public Feed {
            positive("l1-cache-sec", l1CacheSec);
            positive("redis-fresh-sec", redisFreshSec);
            positive("redis-keep-sec", redisKeepSec);
            positive("lock-ttl-ms", lockTtlMs);
            positive("wait-poll-ms", waitPollMs);
            positive("wait-max-ms", waitMaxMs);
            if (redisFreshSec >= redisKeepSec) {
                throw new IllegalArgumentException("sparta.video.feed.redis-fresh-sec must be below redis-keep-sec");
            }
            if (waitPollMs > waitMaxMs) {
                throw new IllegalArgumentException("sparta.video.feed.wait-poll-ms must be at most wait-max-ms");
            }
        }

        private static void positive(String name, Integer value) {
            if (value == null || value < 1) {
                throw new IllegalArgumentException("sparta.video.feed." + name + " must be at least 1");
            }
        }
    }
}
