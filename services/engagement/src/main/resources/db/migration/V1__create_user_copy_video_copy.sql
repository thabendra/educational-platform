-- Engagement's read-only copies (ENG-01, §8.9, PLT-06): people from Account and the AVAILABLE and DELETED videos from
-- Video. Only the listeners and the resync jobs write them; feature code only reads. Public data only, never email.

-- pg_trgm for the search indexes here and in ENG-10 (deploy/sql/bootstrap-databases.sql makes it on the real
-- databases; IF NOT EXISTS keeps this safe there and makes it in the test databases).
CREATE EXTENSION IF NOT EXISTS pg_trgm;

-- user_copy: every role. Two field groups, each with its own version (decision D199 a): the profile (role and names;
-- account.created and account.renamed) and the status (account.created, suspended, reactivated, removed). A group is
-- always written whole, and account.renamed carries no status, account.suspended no names. Both are Account's version
-- plus 1 (D200 a). The spec's single version is split as for every copy (PLT-06).
CREATE TABLE user_copy (
    user_id         uuid        NOT NULL,
    role            varchar(16),
    username        varchar(30),             -- customers
    first_name      varchar(50),
    last_name       varchar(50),
    vendor_name     varchar(50),             -- vendors: the channel name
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

-- Find people (FR-FR-02): admins and suspended customers can never match.
CREATE INDEX user_copy_username_trgm_idx ON user_copy USING gin (lower(username) gin_trgm_ops)
    WHERE role = 'CUSTOMER' AND status = 'ACTIVE';
CREATE INDEX user_copy_fullname_trgm_idx ON user_copy
    USING gin (lower(coalesce(first_name, '') || ' ' || coalesce(last_name, '')) gin_trgm_ops)
    WHERE role = 'CUSTOMER' AND status = 'ACTIVE';
-- My subscriptions search (FR-SB-01).
CREATE INDEX user_copy_vendor_name_trgm_idx ON user_copy USING gin (lower(vendor_name) gin_trgm_ops)
    WHERE role = 'VENDOR';

-- video_copy: AVAILABLE and DELETED videos only (§5.13; a video not here is not Available). Two field groups: the
-- video (vendor_id, status, title; Video's row version plus 1, D200 a) and the channel name, set on every row of the
-- vendor (channel_name_version: Account's version plus 1, as Video's video.published and account.renamed carry it).
CREATE TABLE video_copy (
    video_id              uuid        NOT NULL,
    vendor_id             uuid,
    status                varchar(16),
    title                 varchar(100),
    version               bigint      NOT NULL DEFAULT 0,
    channel_name          varchar(50),
    channel_name_version  bigint      NOT NULL DEFAULT 0,
    updated_at            timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT video_copy_pk PRIMARY KEY (video_id),
    CONSTRAINT video_copy_status_ck CHECK (status IS NULL OR status IN ('AVAILABLE', 'DELETED'))
);

CREATE TRIGGER video_copy_set_updated_at BEFORE UPDATE ON video_copy
    FOR EACH ROW EXECUTE FUNCTION sparta_copy_set_updated_at();

-- A channel rename reaches all of the vendor's rows (Flow 17).
CREATE INDEX video_copy_vendor_idx ON video_copy (vendor_id);
-- Liked search by title or channel (FR-LK-03, ENG-10).
CREATE INDEX video_copy_title_trgm_idx ON video_copy USING gin (lower(title) gin_trgm_ops) WHERE status = 'AVAILABLE';
CREATE INDEX video_copy_channel_trgm_idx ON video_copy USING gin (lower(channel_name) gin_trgm_ops)
    WHERE status = 'AVAILABLE';
