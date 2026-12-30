-- vendor_copy: Video's read-only copy of each vendor's channel name, status and content-rights flag from Account,
-- plus Engagement's subscriber count (VID-01, §8.8, PLT-06). Only Account's events and the resync write it.
-- One field group per thing an event carries, each with its own version (decision D116 a): account.renamed has no
-- status and account.suspended no name, and a group is always written whole. All three are Account's aggregateVersion;
-- subs_version is Engagement's (VID-19). The spec's single name group is split as for every copy (PLT-06).
CREATE TABLE vendor_copy (
    vendor_id       uuid        NOT NULL,
    channel_name    varchar(50),
    name_version    bigint      NOT NULL DEFAULT 0,
    status          varchar(16),
    status_version  bigint      NOT NULL DEFAULT 0,
    rights_accepted boolean     NOT NULL DEFAULT false,
    rights_version  bigint      NOT NULL DEFAULT 0,
    subscribers     integer     NOT NULL DEFAULT 0,
    subs_version    bigint      NOT NULL DEFAULT 0,
    updated_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT vendor_copy_pk PRIMARY KEY (vendor_id),
    CONSTRAINT vendor_copy_status_ck CHECK (status IS NULL OR status IN ('INVITED', 'ACTIVE', 'SUSPENDED', 'DELETED')),
    CONSTRAINT vendor_copy_subscribers_ck CHECK (subscribers >= 0)
);

-- A copy's trigger only sets updated_at (db/copy V0_4): its versions are the sources', not the common version rule.
CREATE TRIGGER vendor_copy_set_updated_at BEFORE UPDATE ON vendor_copy
    FOR EACH ROW EXECUTE FUNCTION sparta_copy_set_updated_at();

-- Channel search (FR-HF-04, VID-15): part of a channel name, ignoring capital letters; a removed vendor's channel is
-- not found (FR-HF-06), a suspended one's is (E-4). pg_trgm is made by deploy/sql/bootstrap-databases.sql; IF NOT
-- EXISTS keeps this safe where it is not (the test databases).
CREATE EXTENSION IF NOT EXISTS pg_trgm;
CREATE INDEX vendor_copy_channel_name_trgm_idx ON vendor_copy USING gin (lower(channel_name) gin_trgm_ops)
    WHERE status IN ('ACTIVE', 'SUSPENDED');
