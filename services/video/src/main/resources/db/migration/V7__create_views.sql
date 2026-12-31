-- views: the last counted view per customer and video, so a view counts once per 24 h (VID-12, §8.8, FR-RS-07).
-- Rows older than 24 h are purged (VID-24); a deleted video's rows go with it (VID-16).
CREATE TABLE views (
    user_id          uuid         NOT NULL,
    video_id         uuid         NOT NULL,
    last_counted_at  timestamptz  NOT NULL,
    CONSTRAINT views_pk PRIMARY KEY (user_id, video_id),
    CONSTRAINT views_video_id_fk FOREIGN KEY (video_id) REFERENCES videos (id)
);

-- The purge after 24 h (VID-24).
CREATE INDEX views_last_idx ON views (last_counted_at);
-- Deleting a video's rows with it (VID-16).
CREATE INDEX views_video_idx ON views (video_id);
