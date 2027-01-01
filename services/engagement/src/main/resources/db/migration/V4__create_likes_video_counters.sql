-- likes: one row per customer and video (ENG-09, §8.9, §5.13). Set a state, never toggle: like is INSERT … ON CONFLICT
-- on the key, unlike a soft delete (unliked_at), so Undo within engagement.likes.undo-sec keeps liked_at and the video
-- returns to its place in the Liked list (FR-LK-02). The hourly purge removes unliked rows past the Undo window.
-- Who liked what is private (FR-LK-07).
CREATE TABLE likes (
    user_id     uuid        NOT NULL,
    video_id    uuid        NOT NULL,
    liked_at    timestamptz NOT NULL DEFAULT now(),
    unliked_at  timestamptz,
    CONSTRAINT likes_pk PRIMARY KEY (user_id, video_id)
);

-- The Liked list, newest first (FR-LK-01, ENG-10).
CREATE INDEX likes_user_liked_idx ON likes (user_id, liked_at DESC, video_id) WHERE unliked_at IS NULL;
-- A video's likes: the clean-up on video.deleted (ENG-13) and the recount (ENG-11).
CREATE INDEX likes_video_idx ON likes (video_id);
-- The hourly purge of unliked rows (PurgeJob needs an index that starts with its time column).
CREATE INDEX likes_unliked_idx ON likes (unliked_at) WHERE unliked_at IS NOT NULL;

-- video_counters: the like total per video (§5.13), changed in the same transaction as the row. version goes up by 1
-- on every change and is sent as the event's aggregateVersion (ENG-11). Never negative.
CREATE TABLE video_counters (
    video_id    uuid        NOT NULL,
    likes       integer     NOT NULL DEFAULT 0,
    version     bigint      NOT NULL DEFAULT 0,
    updated_at  timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT video_counters_pk PRIMARY KEY (video_id),
    CONSTRAINT video_counters_nonneg_ck CHECK (likes >= 0)
);

-- The version is set by the statements themselves, so the trigger that only sets updated_at (db/copy V0_4, PLT-06).
CREATE TRIGGER video_counters_set_updated_at BEFORE UPDATE ON video_counters
    FOR EACH ROW EXECUTE FUNCTION sparta_copy_set_updated_at();
