-- friend_pairs: one row per pair of customers, for the request, the friendship or the decline (ENG-03, §8.9, §5.14).
-- Keyed by (user_lo, user_hi) = (smaller id, larger id), so A→B and B→A share one row; requester_id says who asked,
-- so whose Received tab it is in. A decline keeps the row for the 7-day rule; the retention job purges it (ENG-14).
CREATE TABLE friend_pairs (
    id             uuid        NOT NULL,
    user_lo        uuid        NOT NULL,
    user_hi        uuid        NOT NULL,
    requester_id   uuid        NOT NULL,
    status         varchar(16) NOT NULL,
    declined_at    timestamptz,
    requested_at   timestamptz NOT NULL DEFAULT now(),   -- when the current request was sent (the Requests tab order)
    friends_since  timestamptz,
    created_at     timestamptz NOT NULL DEFAULT now(),
    updated_at     timestamptz NOT NULL DEFAULT now(),
    version        bigint      NOT NULL DEFAULT 0,
    CONSTRAINT friend_pairs_pk PRIMARY KEY (id),
    CONSTRAINT friend_pairs_pair_uk UNIQUE (user_lo, user_hi),
    CONSTRAINT friend_pairs_order_ck CHECK (user_lo < user_hi),
    CONSTRAINT friend_pairs_requester_ck CHECK (requester_id IN (user_lo, user_hi)),
    CONSTRAINT friend_pairs_status_ck CHECK (status IN ('PENDING', 'FRIENDS', 'DECLINED')),
    CONSTRAINT friend_pairs_declined_ck CHECK ((status = 'DECLINED') = (declined_at IS NOT NULL)),
    CONSTRAINT friend_pairs_friends_ck CHECK ((status = 'FRIENDS') = (friends_since IS NOT NULL))
);

-- The common rule (PLT-03): every UPDATE raises version and sets updated_at.
CREATE TRIGGER friend_pairs_set_updated_at BEFORE UPDATE ON friend_pairs
    FOR EACH ROW EXECUTE FUNCTION sparta_set_updated_at();

-- The friends list and the requests, where I am user_lo or user_hi (FR-FR-01, FR-FR-06).
CREATE INDEX friend_pairs_lo_status_idx ON friend_pairs (user_lo, status);
CREATE INDEX friend_pairs_hi_status_idx ON friend_pairs (user_hi, status);
-- The retention purge of old declines (ENG-14).
CREATE INDEX friend_pairs_declined_idx ON friend_pairs (declined_at) WHERE status = 'DECLINED';

-- user_counters: the counters behind the per-person limits (§8.9, FR-FR-10, NFR-DI-06): 500 friends, 50 requests
-- waiting, 1,000 subscriptions (ENG-07). A row is made on first use (INSERT … ON CONFLICT DO NOTHING); the conditional
-- UPDATE … WHERE count < limit is what keeps a limit under parallel requests. Never negative.
CREATE TABLE user_counters (
    user_id        uuid        NOT NULL,
    friends        integer     NOT NULL DEFAULT 0,
    pending_sent   integer     NOT NULL DEFAULT 0,
    subscriptions  integer     NOT NULL DEFAULT 0,
    updated_at     timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT user_counters_pk PRIMARY KEY (user_id),
    CONSTRAINT user_counters_nonneg_ck CHECK (friends >= 0 AND pending_sent >= 0 AND subscriptions >= 0)
);

-- No version column, so the trigger that only sets updated_at (db/copy V0_4, PLT-06).
CREATE TRIGGER user_counters_set_updated_at BEFORE UPDATE ON user_counters
    FOR EACH ROW EXECUTE FUNCTION sparta_copy_set_updated_at();
