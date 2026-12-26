-- The replies of idempotent operations (CON-04, NFR-DI-02): the same Idempotency-Key again gets the stored reply,
-- and the work is not done twice. The platform starter adds classpath:db/web to Flyway when libs/platform-web is
-- present; it runs after db/common (V0_1), db/outbox (V0_2), db/listener (V0_3), db/copy (V0_4) and db/jobs (V0_5),
-- before the service's own V1.
--
-- The row is inserted as IN_PROGRESS in the operation's own transaction and set to DONE with the reply before the
-- commit, so the reply and the work are saved together; a rollback leaves no row, and a retry runs again.
-- Not a changing table in the §8.3 sense: no version, no updated_at trigger.
CREATE TABLE idempotency_record (
    scope        varchar(80) NOT NULL,                 -- the operation, e.g. video.startUpload
    owner        varchar(64) NOT NULL,                 -- the user id, or ip:<address hash> for public operations
    idem_key     uuid        NOT NULL,                 -- the client's key (not "key", an SQL keyword)
    request_hash char(64)    NOT NULL,                 -- SHA-256 hex of the normalised request
    status       varchar(16) NOT NULL,
    reply_status integer,
    reply_body   jsonb,
    created_at   timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT idempotency_record_pk PRIMARY KEY (scope, owner, idem_key),
    CONSTRAINT idempotency_record_status_ck CHECK (status IN ('IN_PROGRESS', 'DONE'))
);

-- The purge after shared.idempotency.retention-hours (24), daily (PLT-07 job <service>.purge-idempotency).
CREATE INDEX idempotency_record_created_at_idx ON idempotency_record (created_at);

-- An insert and an update per request, and a daily delete: clean dead rows early.
ALTER TABLE idempotency_record SET (autovacuum_vacuum_scale_factor = 0.02);
