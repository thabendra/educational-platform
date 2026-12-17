-- The job lock of every service with scheduled work (PLT-07, §6.3, §8.12).
-- Services with jobs add classpath:db/jobs to their Flyway locations; it runs after db/common (V0_1)
-- and before the service's own V1.
--
-- One row per job: the lease (locked_until, locked_by, locked_at) and the last results.
-- The lease is taken, renewed and released with one statement each, using the database's now() only,
-- so clocks that differ between pods don't matter. Not a changing table in the §8.3 sense: no version.
CREATE TABLE job_lock (
    name            varchar(80)  NOT NULL,
    locked_until    timestamptz  NOT NULL,
    locked_by       varchar(100) NOT NULL,
    locked_at       timestamptz  NOT NULL,
    last_success_at timestamptz,
    last_failure_at timestamptz,
    last_error      varchar(500),
    CONSTRAINT job_lock_pk PRIMARY KEY (name),
    -- service, dot, lowercase words with hyphens; no underscores (e.g. notification.purge-notices)
    CONSTRAINT job_lock_name_ck CHECK (name ~ '^[a-z]+\.[a-z0-9-]+$')
);
