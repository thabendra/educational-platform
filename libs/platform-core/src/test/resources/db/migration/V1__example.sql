-- Test-only table from the PLT-03 spec (example_table), following the SQL conventions.
CREATE TABLE example (
    id          uuid        NOT NULL,
    name        varchar(50) NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now(),
    version     bigint      NOT NULL DEFAULT 0,
    CONSTRAINT example_pk PRIMARY KEY (id),
    CONSTRAINT example_version_ck CHECK (version >= 0)
);

CREATE TRIGGER example_set_updated_at BEFORE UPDATE ON example
    FOR EACH ROW EXECUTE FUNCTION sparta_set_updated_at();
