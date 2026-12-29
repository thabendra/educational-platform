-- vendor_invites: the set-password links of vendors and the Super Admin (ACC-15, §8.6), as ACC-15 defines the table.
-- Made early, in ACC-13 (decision D29 a): the Vendors list shows the latest link's status while a vendor is INVITED
-- (CR-25), so the table must exist before ACC-15 writes the first rows. Version 7 is ACC-15's own number; Flyway runs
-- versions out of order (PLT-01), so V3, V5 and V6 can still come later.
CREATE TABLE vendor_invites (
    id          uuid        NOT NULL,
    user_id     uuid        NOT NULL,
    token_hash  char(64)    NOT NULL,
    status      varchar(16) NOT NULL,
    expires_at  timestamptz NOT NULL,
    used_at     timestamptz,
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now(),
    version     bigint      NOT NULL DEFAULT 0,
    CONSTRAINT vendor_invites_pk PRIMARY KEY (id),
    CONSTRAINT vendor_invites_token_hash_uk UNIQUE (token_hash),
    CONSTRAINT vendor_invites_user_id_fk FOREIGN KEY (user_id) REFERENCES users (id),
    CONSTRAINT vendor_invites_status_ck CHECK (status IN ('SENT', 'USED', 'EXPIRED'))
);

-- Resend expires the SENT rows of a user; the Vendors list reads a user's latest link.
CREATE INDEX vendor_invites_user_status_idx ON vendor_invites (user_id, status);
-- The 30-day purge of used and expired links (ACC-23).
CREATE INDEX vendor_invites_updated_idx ON vendor_invites (updated_at) WHERE status <> 'SENT';

-- updated_at is set only here, and an UPDATE that does not raise version is refused (PLT-03, A-29).
CREATE TRIGGER vendor_invites_set_updated_at BEFORE UPDATE ON vendor_invites
    FOR EACH ROW EXECUTE FUNCTION sparta_set_updated_at();
