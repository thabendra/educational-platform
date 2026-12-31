-- processing_jobs: each processing attempt of a video (VID-04, §8.8): complete makes attempt 1 QUEUED with its
-- process.video message; the Worker's results move it (VID-07). Kept 30 days (VID-24).
CREATE TABLE processing_jobs (
    id          uuid         NOT NULL,   -- the jobId of process.video
    video_id    uuid         NOT NULL,
    attempt     smallint     NOT NULL,
    status      varchar(16)  NOT NULL,
    error       varchar(500),
    started_at  timestamptz,
    finished_at timestamptz,
    created_at  timestamptz  NOT NULL DEFAULT now(),
    updated_at  timestamptz  NOT NULL DEFAULT now(),
    version     bigint       NOT NULL DEFAULT 0,
    CONSTRAINT processing_jobs_pk PRIMARY KEY (id),
    CONSTRAINT processing_jobs_attempt_uk UNIQUE (video_id, attempt),
    CONSTRAINT processing_jobs_video_id_fk FOREIGN KEY (video_id) REFERENCES videos (id),
    CONSTRAINT processing_jobs_attempt_ck CHECK (attempt BETWEEN 1 AND 3),
    CONSTRAINT processing_jobs_status_ck CHECK (status IN ('QUEUED', 'RUNNING', 'DONE', 'FAILED'))
);

-- The 30-day purge (VID-24).
CREATE INDEX processing_jobs_created_idx ON processing_jobs (created_at);

CREATE TRIGGER processing_jobs_set_updated_at BEFORE UPDATE ON processing_jobs
    FOR EACH ROW EXECUTE FUNCTION sparta_set_updated_at();
