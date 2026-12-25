-- Shaped like video_copy (PLT-06 database.copies_in_sparta): the video group by the row key, the channel group
-- keyed by vendor_id, so one rename reaches every video of the vendor.
CREATE TABLE test_video_copy (
    video_id             uuid        NOT NULL,
    vendor_id            uuid,
    status               varchar(16),
    title                varchar(120),
    version              bigint      NOT NULL DEFAULT 0,
    channel_name         varchar(80),
    channel_name_version bigint      NOT NULL DEFAULT 0,
    updated_at           timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT test_video_copy_pk PRIMARY KEY (video_id)
);

CREATE INDEX test_video_copy_vendor_idx ON test_video_copy (vendor_id);

CREATE TRIGGER test_video_copy_set_updated_at BEFORE UPDATE ON test_video_copy
    FOR EACH ROW EXECUTE FUNCTION sparta_copy_set_updated_at();
