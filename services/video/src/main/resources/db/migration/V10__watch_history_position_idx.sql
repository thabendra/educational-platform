-- The rows that still have a resume point, oldest first (VID-24, D196 a): video.clear-old-positions clears those
-- older than 7 days every day, so it reads only what is left to clear, never the History rows it cleared before.
CREATE INDEX watch_history_position_idx ON watch_history (last_watched_at)
    WHERE position_s IS NOT NULL OR played_s > 0;
