-- uploads: one row only while a video is uploading (VID-02, §8.8). Complete (VID-04), cancel (VID-05) and the sweeper
-- (VID-06) delete it; its existence is HasActiveUpload's answer (FR-UP-20).
CREATE TABLE uploads (
    id               uuid          NOT NULL,   -- the uploadId
    video_id         uuid          NOT NULL,
    vendor_id        uuid          NOT NULL,
    s3_upload_id     varchar(1024) NOT NULL,
    credential_hash  char(64)      NOT NULL,   -- so cancel and the sweeper can end or delete upcred:{hash}
    thumbnail_ext    varchar(3)    NOT NULL,   -- jpg | png: the raw thumbnail's key, for process.video (VID-04)
    last_activity_at timestamptz   NOT NULL,   -- the heartbeat of the 10-minute rule (FR-UP-12)
    pause_kind       varchar(8),               -- MANUAL; a network pause makes no call
    paused_at        timestamptz,
    created_at       timestamptz   NOT NULL DEFAULT now(),
    updated_at       timestamptz   NOT NULL DEFAULT now(),
    version          bigint        NOT NULL DEFAULT 0,
    CONSTRAINT uploads_pk PRIMARY KEY (id),
    CONSTRAINT uploads_vendor_uk UNIQUE (vendor_id),   -- one upload at a time per vendor (FR-UP-21)
    CONSTRAINT uploads_video_uk UNIQUE (video_id),
    CONSTRAINT uploads_video_id_fk FOREIGN KEY (video_id) REFERENCES videos (id),
    CONSTRAINT uploads_pause_ck CHECK (pause_kind IS NULL OR pause_kind = 'MANUAL'),
    CONSTRAINT uploads_thumbnail_ext_ck CHECK (thumbnail_ext IN ('jpg', 'png'))
);

-- The sweeper (VID-06).
CREATE INDEX uploads_activity_idx ON uploads (last_activity_at);

CREATE TRIGGER uploads_set_updated_at BEFORE UPDATE ON uploads
    FOR EACH ROW EXECUTE FUNCTION sparta_set_updated_at();
