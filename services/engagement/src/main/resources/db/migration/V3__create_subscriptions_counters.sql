-- subscriptions: who follows which channel (ENG-07, §8.9, §5.13). A channel is a vendor, channel_id their user id.
-- Set a state, never toggle: subscribe is INSERT … ON CONFLICT DO NOTHING, unsubscribe DELETE … RETURNING, and the
-- counters below move only when a row really changed (FR-SB-04, NFR-DI-02). Who follows whom is private.
CREATE TABLE subscriptions (
    user_id     uuid        NOT NULL,
    channel_id  uuid        NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now(),   -- the date subscribed (FR-SB-01)
    CONSTRAINT subscriptions_pk PRIMARY KEY (user_id, channel_id)
);

-- My subscriptions, newest first (FR-SB-01).
CREATE INDEX subscriptions_user_created_idx ON subscriptions (user_id, created_at DESC);
-- The subscribers of a channel: ENG-08's fan-out, ENG-13's vendor removal, ENG-11's recount.
CREATE INDEX subscriptions_channel_idx ON subscriptions (channel_id, user_id);

-- channel_counters: the subscriber total per channel (§5.13), changed in the same transaction as the row. version
-- goes up by 1 on every change and is sent as the event's aggregateVersion (ENG-11). Never negative.
CREATE TABLE channel_counters (
    channel_id   uuid        NOT NULL,
    subscribers  integer     NOT NULL DEFAULT 0,
    version      bigint      NOT NULL DEFAULT 0,
    updated_at   timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT channel_counters_pk PRIMARY KEY (channel_id),
    CONSTRAINT channel_counters_nonneg_ck CHECK (subscribers >= 0)
);

-- The version is set by the statements themselves, so the trigger that only sets updated_at (db/copy V0_4, PLT-06).
CREATE TRIGGER channel_counters_set_updated_at BEFORE UPDATE ON channel_counters
    FOR EACH ROW EXECUTE FUNCTION sparta_copy_set_updated_at();

-- count_dirty: the items whose totals ENG-11's 5-second job must send, oldest first (§8.9); likes use it too (ENG-09).
-- A mark is INSERT … ON CONFLICT DO NOTHING, so since keeps the first change (D229 a).
CREATE TABLE count_dirty (
    item_type  varchar(8)  NOT NULL,
    item_id    uuid        NOT NULL,
    since      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT count_dirty_pk PRIMARY KEY (item_type, item_id),
    CONSTRAINT count_dirty_type_ck CHECK (item_type IN ('VIDEO', 'CHANNEL'))
);

CREATE INDEX count_dirty_since_idx ON count_dirty (since);
