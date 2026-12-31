package com.sparta.video.history;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

/**
 * Whether a video is AVAILABLE, and its duration, for the position saves (VID-11, D158 a): about 100 saves a second
 * ask, so each pod keeps the answer 5 s (at most 10,000 videos). A video deleted meanwhile can take saves for up to
 * 5 s more; VID-16 removes its rows with it.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class AvailableVideos {

    static final Duration TTL = Duration.ofSeconds(5);
    static final int MAX_VIDEOS = 10_000;

    private final JdbcTemplate sql;
    private final Cache<UUID, Optional<Integer>> durations = Caffeine.newBuilder().expireAfterWrite(TTL)
            .maximumSize(MAX_VIDEOS).build();

    public AvailableVideos(JdbcTemplate sql) {
        this.sql = sql;
    }

    /** The duration in seconds of an AVAILABLE video; empty for any other status or an unknown id. */
    public Optional<Integer> duration(UUID videoId) {
        return durations.get(videoId, id -> sql.queryForList("SELECT duration_s FROM videos WHERE id = ? AND"
                + " status = 'AVAILABLE'", Integer.class, id).stream().findFirst().map(d -> d == null ? 0 : d));
    }
}
