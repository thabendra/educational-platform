-- action_log: the append-only log of the Super Admin's actions on customers and vendors (ACC-14, FR-CM-07, FR-VM-10,
-- §8.6), kept 1 year (ACC-23's purge). ACC-14 writes SUSPEND and REACTIVATE; ACC-15 to ACC-18 the vendor actions.
-- The spec names it V5; V9 is the next free number (PLT-03, decision D52 a). The reason is private: only the Super
-- Admin sees it, and it is never logged.
CREATE TABLE action_log (
    id          uuid         NOT NULL,
    actor_id    uuid         NOT NULL,
    target_id   uuid         NOT NULL,
    target_role varchar(16)  NOT NULL,
    action      varchar(32)  NOT NULL,
    reason      varchar(500),
    details     jsonb,
    created_at  timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT action_log_pk PRIMARY KEY (id),
    CONSTRAINT action_log_target_id_fk FOREIGN KEY (target_id) REFERENCES users (id),
    CONSTRAINT action_log_actor_id_fk FOREIGN KEY (actor_id) REFERENCES users (id),
    CONSTRAINT action_log_action_ck CHECK (action IN ('SUSPEND', 'REACTIVATE', 'CREATE_VENDOR', 'RESEND_INVITE',
        'RENAME_VENDOR', 'REMOVE_VENDOR')),
    CONSTRAINT action_log_target_role_ck CHECK (target_role IN ('CUSTOMER', 'VENDOR'))
);

-- The log of one account (FR-CM-07), and the whole log by time and the 1-year purge.
CREATE INDEX action_log_target_created_idx ON action_log (target_id, created_at);
CREATE INDEX action_log_created_idx ON action_log (created_at);

-- Append-only: the app's role may add and read rows, and delete them for the purge, never change one. The role is
-- <database>_app (deploy/sql/bootstrap-databases.sql); a database without it (the tests') has nothing to revoke.
DO $$
DECLARE
    app_role text := current_database() || '_app';
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = app_role) THEN
        EXECUTE format('REVOKE UPDATE ON action_log FROM %I', app_role);
    END IF;
END
$$;
