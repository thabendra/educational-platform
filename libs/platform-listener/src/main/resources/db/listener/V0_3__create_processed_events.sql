-- Events already handled, per consumer, so a repeated event is skipped (PLT-05, §8.3).
-- In the databases of the listening services (Video, Engagement, Chat, Notification); Account and the Worker have none.
-- The platform starter adds classpath:db/listener to Flyway when this library is present; it runs after db/common
-- (V0_1) and db/outbox (V0_2), before db/jobs (V0_5) and the service's own V1.
--
-- The listener base inserts the row as the first statement of the handler's transaction: the row and the handler's
-- work are saved together or not at all. Not a changing table in the §8.3 sense: no version, no updated_at trigger.
CREATE TABLE processed_events (
    consumer     varchar(80) NOT NULL,                 -- the queue address, e.g. sparta-notification--video-events
    event_id     uuid        NOT NULL,
    event_type   varchar(64) NOT NULL,
    processed_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT processed_events_pk PRIMARY KEY (consumer, event_id)
);

-- The purge after shared.processed-events.retention-days (15, longer than SQS keeps any message: 14 days).
CREATE INDEX processed_events_processed_at_idx ON processed_events (processed_at);

-- Many inserts and a daily delete: clean dead rows early.
ALTER TABLE processed_events SET (autovacuum_vacuum_scale_factor = 0.02);
