-- The outbox of every service that sends events (PLT-04, A-15, §8.3).
-- The platform starter adds classpath:db/outbox to Flyway when this library is present; it runs after
-- db/common (V0_1) and before the service's own V1.
--
-- One row per event, written in the same transaction as the change it describes; the relay sends it later
-- and sets published_at. Not a changing table in the §8.3 sense: no version, no updated_at trigger.
CREATE TABLE outbox (
    id                uuid         NOT NULL,                -- = eventId, UUIDv7
    destination       varchar(80)  NOT NULL,                -- topic:sparta-video-events, queue:sparta-jobs, email:<template>
    type              varchar(64)  NOT NULL,                -- e.g. video.published
    schema_version    integer      NOT NULL,
    aggregate_id      uuid         NOT NULL,
    aggregate_version bigint       NOT NULL,
    request_id        uuid,
    traceparent       varchar(55),
    payload           jsonb        NOT NULL,
    occurred_at       timestamptz  NOT NULL DEFAULT now(),
    published_at      timestamptz,
    attempts          integer      NOT NULL DEFAULT 0,
    next_attempt_at   timestamptz  NOT NULL DEFAULT now(),
    last_error        varchar(500),
    failed_at         timestamptz,                          -- email rows only: given up after 24 h
    CONSTRAINT outbox_pk PRIMARY KEY (id),
    CONSTRAINT outbox_schema_version_ck CHECK (schema_version >= 1),
    CONSTRAINT outbox_attempts_ck CHECK (attempts >= 0),
    CONSTRAINT outbox_destination_ck CHECK (destination ~ '^(topic|queue):sparta-[a-z-]+$'
                                            OR destination ~ '^email:[a-z_]+$')
);

-- The relay's poll. Stays tiny: published and failed rows leave it.
CREATE INDEX outbox_unpublished_idx ON outbox (next_attempt_at, id)
    WHERE published_at IS NULL AND failed_at IS NULL;

-- The purge of published rows after shared.outbox.published-retention-days (PLT-07).
CREATE INDEX outbox_published_idx ON outbox (published_at)
    WHERE published_at IS NOT NULL;

-- The purge of given-up email rows after the same retention (PLT-04 decision K2): they are never published, and
-- their payload holds an email address, which must not be kept forever (NFR-PR-02).
CREATE INDEX outbox_failed_idx ON outbox (failed_at)
    WHERE failed_at IS NOT NULL;

-- Rows are inserted, updated and deleted all day: clean dead rows early so the poll index stays small.
ALTER TABLE outbox SET (autovacuum_vacuum_scale_factor = 0.01, autovacuum_analyze_scale_factor = 0.02);
