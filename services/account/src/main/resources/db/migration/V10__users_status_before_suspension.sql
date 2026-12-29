-- The status an account had when it was suspended (ACC-16, FR-VM-05, FR-VM-06): reactivate restores it, so an
-- INVITED vendor suspended before setting a password is INVITED again, and their invite link works once more. ACTIVE
-- for every other suspension (customers and active vendors, decision D64 a); NULL while not suspended, and for the
-- accounts suspended before this column existed, which reactivate brings back to ACTIVE.
-- The spec names it V8; V8 and V9 were taken, and a migration may not be numbered below main's latest (PLT-03).
ALTER TABLE users ADD COLUMN status_before_suspension varchar(16) NULL,
    ADD CONSTRAINT users_status_before_suspension_ck CHECK (status_before_suspension IN ('ACTIVE', 'INVITED'));
