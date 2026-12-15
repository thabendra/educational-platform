-- Test-only table for Constraints: a unique constraint and a case-insensitive unique index (SQL conventions).
CREATE TABLE example_tag (
    id          uuid        NOT NULL,
    label       varchar(50) NOT NULL,
    code        varchar(20) NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now(),
    version     bigint      NOT NULL DEFAULT 0,
    CONSTRAINT example_tag_pk PRIMARY KEY (id),
    CONSTRAINT example_tag_code_uk UNIQUE (code),
    CONSTRAINT example_tag_version_ck CHECK (version >= 0)
);

CREATE UNIQUE INDEX example_tag_label_uk ON example_tag (lower(label));

CREATE TRIGGER example_tag_set_updated_at BEFORE UPDATE ON example_tag
    FOR EACH ROW EXECUTE FUNCTION sparta_set_updated_at();
