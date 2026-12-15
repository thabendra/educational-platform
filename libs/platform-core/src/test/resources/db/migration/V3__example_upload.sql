-- Test-only table for browser retry ids (PLT-03 AC-6, NFR-DI-02): the browser makes client_id once per
-- create and sends it again on every retry; unique (owner_id, client_id) lets a retry find the first row.
CREATE TABLE example_upload (
    id          uuid        NOT NULL,
    owner_id    uuid        NOT NULL,
    client_id   uuid        NOT NULL,
    name        varchar(50) NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now(),
    version     bigint      NOT NULL DEFAULT 0,
    CONSTRAINT example_upload_pk PRIMARY KEY (id),
    CONSTRAINT example_upload_owner_id_client_id_uk UNIQUE (owner_id, client_id),
    CONSTRAINT example_upload_version_ck CHECK (version >= 0)
);

CREATE TRIGGER example_upload_set_updated_at BEFORE UPDATE ON example_upload
    FOR EACH ROW EXECUTE FUNCTION sparta_set_updated_at();
