-- delete_jobs: the pending file clean-up of a deleted video (VID-16, §8.8, FR-UP-15, BR-UP-05). The video is hidden
-- (DELETING) in the same transaction that adds the row; the job video.delete-jobs deletes the files, then the row.
-- A row left by a pod that died is taken again by the next run (NFR-RE-07).
CREATE TABLE delete_jobs (
    video_id     uuid          NOT NULL,
    attempts     smallint      NOT NULL DEFAULT 0,
    next_try_at  timestamptz   NOT NULL,
    last_error   varchar(500),
    created_at   timestamptz   NOT NULL DEFAULT now(),
    CONSTRAINT delete_jobs_pk PRIMARY KEY (video_id),
    CONSTRAINT delete_jobs_video_id_fk FOREIGN KEY (video_id) REFERENCES videos (id),
    CONSTRAINT delete_jobs_attempts_ck CHECK (attempts BETWEEN 0 AND 3)
);

-- The job's poll: the rows whose next try is due.
CREATE INDEX delete_jobs_next_idx ON delete_jobs (next_try_at);
