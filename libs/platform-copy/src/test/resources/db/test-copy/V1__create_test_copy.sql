-- The spec's test table (PLT-06 test_data): two field groups, so one row can get them from two sources.
CREATE TABLE test_copy (
    id            uuid        NOT NULL,
    name          varchar(80),
    status        varchar(16),
    name_version  bigint      NOT NULL DEFAULT 0,
    score         integer,
    score_version bigint      NOT NULL DEFAULT 0,
    updated_at    timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT test_copy_pk PRIMARY KEY (id)
);

CREATE TRIGGER test_copy_set_updated_at BEFORE UPDATE ON test_copy
    FOR EACH ROW EXECUTE FUNCTION sparta_copy_set_updated_at();
