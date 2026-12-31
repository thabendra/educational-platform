-- watch_history: History and the resume point in one row per customer and video (VID-11, §8.8). The first save,
-- after 10 s of watching, makes the row (FR-HI-01); every save moves it to the top. played_s is the real playback
-- since the last view, over several visits (CR-20, VID-12). Rows older than 90 days are purged (VID-24); a deleted
-- video's rows go with it (VID-16).
CREATE TABLE watch_history (
    user_id          uuid         NOT NULL,
    video_id         uuid         NOT NULL,
    position_s       integer,                              -- empty = no resume point (ended, FR-RS-06)
    played_s         integer      NOT NULL DEFAULT 0,
    finished         boolean      NOT NULL DEFAULT false,  -- the "Watched" label (FR-HI-02)
    last_watched_at  timestamptz  NOT NULL,
    created_at       timestamptz  NOT NULL DEFAULT now(),
    updated_at       timestamptz  NOT NULL DEFAULT now(),
    version          bigint       NOT NULL DEFAULT 0,
    CONSTRAINT watch_history_pk PRIMARY KEY (user_id, video_id),
    CONSTRAINT watch_history_video_id_fk FOREIGN KEY (video_id) REFERENCES videos (id),
    CONSTRAINT watch_history_position_ck CHECK (position_s IS NULL OR position_s >= 0),
    CONSTRAINT watch_history_played_ck CHECK (played_s >= 0)
);

-- The History list, newest first (FR-HI-08).
CREATE INDEX watch_history_user_recent_idx ON watch_history (user_id, last_watched_at DESC);
-- Deleting a video's rows with it (VID-16).
CREATE INDEX watch_history_video_idx ON watch_history (video_id);
-- The 90-day purge (VID-24).
CREATE INDEX watch_history_last_idx ON watch_history (last_watched_at);

CREATE TRIGGER watch_history_set_updated_at BEFORE UPDATE ON watch_history
    FOR EACH ROW EXECUTE FUNCTION sparta_set_updated_at();
