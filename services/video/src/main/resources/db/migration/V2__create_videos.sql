-- videos: every video and its state, from the upload to the deletion (VID-02, §8.8, §8.4). Made whole here, with the
-- columns and indexes later specs read (processing WRK-04 / VID-07, home and search VID-13 / VID-15, dashboard VID-09,
-- views VID-12, likes VID-19, deletion VID-16, reported reasons VID-23), so they add no column of their own.
CREATE TABLE videos (
    id               uuid          NOT NULL,
    vendor_id        uuid          NOT NULL,
    status           varchar(16)   NOT NULL,
    title            varchar(100)  NOT NULL,
    description      varchar(5000) NOT NULL,
    title_key        varchar(100)  NOT NULL,
    description_key  varchar(5000) NOT NULL,
    thumbnail_key    varchar(200),
    ladder           varchar(8)[],
    file_size        bigint        NOT NULL,
    width            integer       NOT NULL,
    height           integer       NOT NULL,
    duration_s       integer,
    published_at     timestamptz,
    deleted_at       timestamptz,
    rejected_reason  varchar(500),
    delete_reason    varchar(500),
    delete_reported  boolean       NOT NULL DEFAULT false,
    view_count       bigint        NOT NULL DEFAULT 0,
    like_count       bigint        NOT NULL DEFAULT 0,
    likes_version    bigint        NOT NULL DEFAULT 0,
    raw_deleted_at   timestamptz,
    created_at       timestamptz   NOT NULL DEFAULT now(),   -- the upload time (FR-UP-03)
    updated_at       timestamptz   NOT NULL DEFAULT now(),
    version          bigint        NOT NULL DEFAULT 0,
    CONSTRAINT videos_pk PRIMARY KEY (id),
    CONSTRAINT videos_status_ck CHECK (status IN ('UPLOADING', 'PREPARING', 'AVAILABLE', 'REJECTED', 'DELETING',
        'DELETE_FAILED', 'DELETED', 'UPLOAD_ENDED')),
    CONSTRAINT videos_counts_ck CHECK (view_count >= 0 AND like_count >= 0)
);

-- A channel's title and description are unique ignoring capital letters and spaces (FR-UP-07, BR-UP-02, CR-11), over
-- the videos that still count: a rejected, ended or deleted video's title can be used again (CR-09).
CREATE UNIQUE INDEX videos_title_uk ON videos (vendor_id, title_key)
    WHERE status IN ('UPLOADING', 'PREPARING', 'AVAILABLE', 'DELETE_FAILED');
-- The description's key on its md5, not the key itself: a btree entry holds at most about 2.7 KB, and a key of 5,000
-- characters can be up to 15 KB (3 bytes each in UTF-8), which fails every insert when it doesn't compress (random
-- text, most scripts other than Latin). The same text has the same md5; two different keys sharing one is not a
-- concern here (a vendor only ever clashes with their own channel). The duplicate check queries md5(...) too.
CREATE UNIQUE INDEX videos_description_uk ON videos (vendor_id, md5(description_key))
    WHERE status IN ('UPLOADING', 'PREPARING', 'AVAILABLE', 'DELETE_FAILED');

-- Home Latest (§5.11), the subscriptions feed and the channel page.
CREATE INDEX videos_latest_idx ON videos (published_at DESC, id DESC) WHERE status = 'AVAILABLE';
CREATE INDEX videos_channel_idx ON videos (vendor_id, published_at DESC, id DESC) WHERE status = 'AVAILABLE';
-- The vendor's own list (FR-VL-04).
CREATE INDEX videos_vendor_list_idx ON videos (vendor_id, created_at DESC);
-- Search and suggestions; pg_trgm is made by V1.
CREATE INDEX videos_title_trgm_idx ON videos USING gin (lower(title) gin_trgm_ops);
-- The dashboard's top 5 (FR-VD-03).
CREATE INDEX videos_top_views_idx ON videos (vendor_id, view_count DESC) WHERE status = 'AVAILABLE';
-- The reported reasons page (FR-VM-09).
CREATE INDEX videos_reported_idx ON videos (deleted_at) WHERE delete_reported;

-- updated_at is set only here, and an UPDATE that does not raise version is refused (PLT-03, A-29).
CREATE TRIGGER videos_set_updated_at BEFORE UPDATE ON videos
    FOR EACH ROW EXECUTE FUNCTION sparta_set_updated_at();
