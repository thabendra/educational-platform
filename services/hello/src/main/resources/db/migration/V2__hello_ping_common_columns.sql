-- hello_ping gets the common columns of PLT-03 (§8.3, A-29). A new migration, not an edit of V1:
-- a migration that has run anywhere is never changed.
ALTER TABLE hello_ping
    ALTER COLUMN created_at SET DEFAULT now(),
    ADD COLUMN updated_at timestamptz NOT NULL DEFAULT now(),
    ADD COLUMN version    bigint      NOT NULL DEFAULT 0,
    ADD CONSTRAINT hello_ping_version_ck CHECK (version >= 0);

-- Constraint names follow the SQL conventions (<table>_pk).
ALTER TABLE hello_ping RENAME CONSTRAINT hello_ping_pkey TO hello_ping_pk;

-- updated_at is set only here, and an UPDATE that does not raise version is refused.
CREATE TRIGGER hello_ping_set_updated_at BEFORE UPDATE ON hello_ping
    FOR EACH ROW EXECUTE FUNCTION sparta_set_updated_at();
