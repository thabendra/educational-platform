-- feedback: a customer's problem or improvement for the team (ACC-19, §8.6, FR-FB-01 to FR-FB-03, CR-15).
-- The spec's V9: V9 and V10 are taken (ACC-14, ACC-16), so this is the next free number (decision D73).
-- The category, severity and priority lists are checked in the app, from the settings, not here: the CR-15 lists can
-- change without a migration. The lengths are checked here too, so a setting can only narrow them (decision D74 a).
CREATE TABLE feedback (
    id                 uuid          NOT NULL,
    customer_id        uuid          NOT NULL,
    client_request_id  uuid          NOT NULL,   -- the request's idempotencyKey: a double click stores one item
    type               varchar(16)   NOT NULL,
    category           varchar(32)   NOT NULL,
    severity           varchar(16),
    priority           varchar(16),
    title              varchar(100)  NOT NULL,
    description        varchar(2000) NOT NULL,
    rating             smallint,
    status             varchar(16)   NOT NULL DEFAULT 'NEW',
    reviewed_at        timestamptz,
    created_at         timestamptz   NOT NULL DEFAULT now(),
    updated_at         timestamptz   NOT NULL DEFAULT now(),
    version            bigint        NOT NULL DEFAULT 0,
    CONSTRAINT feedback_pk PRIMARY KEY (id),
    CONSTRAINT feedback_customer_request_uk UNIQUE (customer_id, client_request_id),
    CONSTRAINT feedback_customer_id_fk FOREIGN KEY (customer_id) REFERENCES users (id),
    CONSTRAINT feedback_type_ck CHECK (type IN ('PROBLEM', 'IMPROVEMENT')),
    CONSTRAINT feedback_type_fields_ck CHECK (
        (type = 'PROBLEM' AND severity IS NOT NULL AND priority IS NULL)
        OR (type = 'IMPROVEMENT' AND priority IS NOT NULL AND severity IS NULL)),
    CONSTRAINT feedback_rating_ck CHECK (rating IS NULL OR rating BETWEEN 1 AND 5),
    CONSTRAINT feedback_status_ck CHECK (status IN ('NEW', 'REVIEWED')),
    CONSTRAINT feedback_title_ck CHECK (char_length(title) BETWEEN 5 AND 100),
    CONSTRAINT feedback_description_ck CHECK (char_length(description) BETWEEN 20 AND 2000)
);

-- At most 5 in 24 hours per customer (FR-FB-03).
CREATE INDEX feedback_customer_created_idx ON feedback (customer_id, created_at);
-- The Super Admin's list and its filters (ACC-20).
CREATE INDEX feedback_status_created_idx ON feedback (status, created_at);
-- The New count on the admin home (FR-FB-05).
CREATE INDEX feedback_new_idx ON feedback (created_at) WHERE status = 'NEW';

-- updated_at is set only here, and an UPDATE that does not raise version is refused (PLT-03, A-29).
CREATE TRIGGER feedback_set_updated_at BEFORE UPDATE ON feedback
    FOR EACH ROW EXECUTE FUNCTION sparta_set_updated_at();
