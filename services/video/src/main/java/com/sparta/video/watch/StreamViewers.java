package com.sparta.video.watch;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * What a stream access leaves in Video Redis (VID-10):
 *
 * <ul>
 *   <li>{@code stream_start:{userId}:{videoId}}: the first access time in ms (SET NX), for the played-time check of
 *       VID-11 and VID-12. Every access sets its life again to 2 × the video's duration, at least 1 h (CR-20).</li>
 *   <li>{@code stream_viewers}: a sorted set of {@code userId:videoId} scored by the last access (D156 a). The gauge
 *       {@code video_active_viewers} drops members older than 90 s and counts the rest, at most every 15 s. Every pod
 *       reports the same number (the dashboard takes the max).</li>
 * </ul>
 *
 * A Redis failure never stops playback: it is logged (WARN {@code stream.start_not_recorded}) and the access goes on.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public final class StreamViewers {

    static final String VIEWERS = "stream_viewers";
    static final String GAUGE = "video.active.viewers";
    static final Duration ACTIVE_WINDOW = Duration.ofSeconds(90);
    static final Duration COUNT_EVERY = Duration.ofSeconds(15);
    static final Duration MIN_LIFE = Duration.ofHours(1);

    private static final Logger log = LoggerFactory.getLogger(StreamViewers.class);

    private final StringRedisTemplate redis;
    private final Clock clock;
    private volatile double active;
    private volatile Instant countedAt = Instant.MIN;

    public StreamViewers(StringRedisTemplate redis, MeterRegistry meters, ObjectProvider<Clock> clock) {
        this.redis = redis;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
        Gauge.builder(GAUGE, this, StreamViewers::active)
                .description("Viewers whose stream cookie was renewed in the last 90 s (all pods)").register(meters);
    }

    static String startKey(UUID userId, UUID videoId) {
        return "stream_start:" + userId + ":" + videoId;
    }

    /** Records an access of {@code userId} to {@code videoId}, a video of {@code durationSec}. */
    public void accessed(UUID userId, UUID videoId, int durationSec) {
        long now = clock.millis();
        String key = startKey(userId, videoId);
        long life = Math.max(MIN_LIFE.toSeconds(), 2L * durationSec);
        try {
            redis.opsForValue().setIfAbsent(key, Long.toString(now));
            redis.expire(key, life, TimeUnit.SECONDS);
            redis.opsForZSet().add(VIEWERS, userId + ":" + videoId, now);
        } catch (RuntimeException e) {
            log.atWarn().addKeyValue("event", "stream.start_not_recorded").addKeyValue("videoId", videoId)
                    .addKeyValue("error", e.getClass().getSimpleName()).log("stream.start_not_recorded");
        }
    }

    /** The first access time of {@code userId} to {@code videoId}'s stream; null when there is none or Redis fails. */
    public Instant startOf(UUID userId, UUID videoId) {
        try {
            String millis = redis.opsForValue().get(startKey(userId, videoId));
            return millis == null ? null : Instant.ofEpochMilli(Long.parseLong(millis));
        } catch (RuntimeException e) {   // Redis down, or a value that is no number: no played time counts (CR-20)
            log.atWarn().addKeyValue("event", "stream.start_not_read").addKeyValue("videoId", videoId)
                    .addKeyValue("error", e.getClass().getSimpleName()).log("stream.start_not_read");
            return null;
        }
    }

    /** The viewers of the last 90 s, counted again when the last count is 15 s old; a failure keeps the last. */
    double active() {
        Instant now = clock.instant();
        if (Duration.between(countedAt, now).compareTo(COUNT_EVERY) >= 0) {
            countedAt = now;
            try {
                redis.opsForZSet().removeRangeByScore(VIEWERS, Double.NEGATIVE_INFINITY,
                        now.minus(ACTIVE_WINDOW).toEpochMilli() - 1.0);
                Long count = redis.opsForZSet().zCard(VIEWERS);
                active = count == null ? 0 : count;
            } catch (RuntimeException e) {
                log.atWarn().addKeyValue("event", "stream.viewers_not_counted")
                        .addKeyValue("error", e.getClass().getSimpleName()).log("stream.viewers_not_counted");
            }
        }
        return active;
    }
}
