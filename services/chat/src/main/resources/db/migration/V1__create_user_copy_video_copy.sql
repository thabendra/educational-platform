-- Chat's read-only copies (CHT-01, §8.10, PLT-06): people from Account and the AVAILABLE and DELETED videos from
-- Video. Written only by the listeners, the resync jobs and, for video_copy, the GetVideoSummary answers of CHT-06 and
-- CHT-07 (same groups, same version rule). Public data only, never email.

-- user_copy: every role (customers chat, vendors answer with the Channel badge, the Super Admin only to be refused).
-- Two field groups, each with its own version (decision D203 a): the profile (role and names; account.created and
-- account.renamed) and the status (account.created, suspended, reactivated, removed), both Account's version plus 1.
CREATE TABLE user_copy (
    user_id         uuid        NOT NULL,
    role            varchar(16),
    username        varchar(30),
    first_name      varchar(50),
    last_name       varchar(50),
    version         bigint      NOT NULL DEFAULT 0,
    status          varchar(16),
    status_version  bigint      NOT NULL DEFAULT 0,
    updated_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT user_copy_pk PRIMARY KEY (user_id),
    CONSTRAINT user_copy_role_ck CHECK (role IS NULL OR role IN ('CUSTOMER', 'VENDOR', 'SUPER_ADMIN')),
    CONSTRAINT user_copy_status_ck CHECK (status IS NULL OR status IN ('ACTIVE', 'SUSPENDED', 'DELETED'))
);

-- A copy's trigger only sets updated_at (db/copy V0_4): its versions are the sources', not the common version rule.
CREATE TRIGGER user_copy_set_updated_at BEFORE UPDATE ON user_copy
    FOR EACH ROW EXECUTE FUNCTION sparta_copy_set_updated_at();

-- video_copy: AVAILABLE and DELETED videos (§8.10; a video whose status isn't AVAILABLE is not Available). Three field
-- groups (D204 a): the video (vendor_id, status; version), the details (title, thumb_key; details_version), both
-- Video's version plus 1, so video.updated changes the details alone and a late one never undoes a delete; and the
-- channel name on every row of the vendor (channel_name_version: Account's version plus 1, as video.published and
-- account.renamed carry it). The thumbnail URL is built when read: the media base URL + '/' + thumb_key (§8.11).
CREATE TABLE video_copy (
    video_id              uuid         NOT NULL,
    vendor_id             uuid,
    status                varchar(16),
    version               bigint       NOT NULL DEFAULT 0,
    title                 varchar(100),
    thumb_key             varchar(200),           -- thumbnails/{videoId}/{version}.jpg
    details_version       bigint       NOT NULL DEFAULT 0,
    channel_name          varchar(50),
    channel_name_version  bigint       NOT NULL DEFAULT 0,
    updated_at            timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT video_copy_pk PRIMARY KEY (video_id),
    CONSTRAINT video_copy_status_ck CHECK (status IS NULL OR status IN ('AVAILABLE', 'DELETED'))
);

CREATE TRIGGER video_copy_set_updated_at BEFORE UPDATE ON video_copy
    FOR EACH ROW EXECUTE FUNCTION sparta_copy_set_updated_at();

-- A channel rename reaches all of the vendor's rows (Flow 17).
CREATE INDEX video_copy_vendor_idx ON video_copy (vendor_id);
