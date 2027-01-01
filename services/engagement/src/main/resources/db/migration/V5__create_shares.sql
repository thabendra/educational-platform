-- shares (ENG-12, §8.9): a video shared with a friend, one row per friend of a click. client_request_id is the
-- web app's idempotencyKey: a repeat of the click inserts nothing (shares_request_uk), so no second notice. Kept
-- engagement.retention.shares-days (ENG-14, shares_created_idx) and deleted with the video (ENG-13, shares_video_idx).
CREATE TABLE shares (
    id                 uuid        NOT NULL,
    from_user          uuid        NOT NULL,
    to_user            uuid        NOT NULL,
    video_id           uuid        NOT NULL,
    client_request_id  uuid        NOT NULL,
    created_at         timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT shares_pk PRIMARY KEY (id),
    CONSTRAINT shares_request_uk UNIQUE (from_user, client_request_id, to_user),
    CONSTRAINT shares_not_self_ck CHECK (from_user <> to_user)
);

CREATE INDEX shares_video_idx ON shares (video_id);
CREATE INDEX shares_created_idx ON shares (created_at);
