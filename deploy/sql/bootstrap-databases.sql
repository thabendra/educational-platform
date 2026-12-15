-- One service's database and its two users (§8.14). Shared by the local PostgreSQL (PLT-02,
-- deploy/local/postgres/init.sh) and the db-bootstrap Job on AWS (PLT-11).
--
-- Run as a superuser with psql, once per service, from the postgres database:
--   psql -v ON_ERROR_STOP=1 -v svc=account -v app_password=... -v migrator_password=... -f bootstrap-databases.sql
--
-- Safe to run again: everything is created only when missing, passwords and grants are set again.
--   <svc>_migrator  owns database <svc> and schema public; used only by the Flyway Job.
--   <svc>_app       reads and writes rows only: no CREATE, no TRUNCATE, no other database.

\set app_user :svc '_app'
\set migrator_user :svc '_migrator'

-- Users (passwords set every time, so a changed secret takes effect).
SELECT format('CREATE ROLE %I LOGIN', :'migrator_user')
 WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'migrator_user') \gexec
SELECT format('CREATE ROLE %I LOGIN', :'app_user')
 WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'app_user') \gexec
SELECT format('ALTER ROLE %I WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD %L', :'migrator_user', :'migrator_password') \gexec
SELECT format('ALTER ROLE %I WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD %L', :'app_user', :'app_password') \gexec

-- The database, owned by the migrator.
SELECT format('CREATE DATABASE %I OWNER %I', :'svc', :'migrator_user')
 WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = :'svc') \gexec

-- Nobody but the service's own two users may connect; nobody may create schemas or temp tables.
SELECT format('REVOKE ALL ON DATABASE %I FROM PUBLIC', :'svc') \gexec
SELECT format('GRANT CONNECT ON DATABASE %I TO %I, %I', :'svc', :'app_user', :'migrator_user') \gexec
SELECT format('GRANT CREATE ON DATABASE %I TO %I', :'svc', :'migrator_user') \gexec

\connect :svc

CREATE EXTENSION IF NOT EXISTS pg_trgm;

SELECT format('ALTER SCHEMA public OWNER TO %I', :'migrator_user') \gexec
REVOKE ALL ON SCHEMA public FROM PUBLIC;
SELECT format('GRANT USAGE ON SCHEMA public TO %I', :'app_user') \gexec

-- Rows only. Tables, sequences and functions the migrator creates later get the same rights,
-- so a new migration needs no extra grant.
SELECT format('ALTER DEFAULT PRIVILEGES FOR ROLE %I IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO %I', :'migrator_user', :'app_user') \gexec
SELECT format('ALTER DEFAULT PRIVILEGES FOR ROLE %I IN SCHEMA public GRANT USAGE, SELECT ON SEQUENCES TO %I', :'migrator_user', :'app_user') \gexec
SELECT format('ALTER DEFAULT PRIVILEGES FOR ROLE %I IN SCHEMA public GRANT EXECUTE ON FUNCTIONS TO %I', :'migrator_user', :'app_user') \gexec
-- And the objects that already exist (a second run after migrations).
SELECT format('GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO %I', :'app_user') \gexec
SELECT format('GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO %I', :'app_user') \gexec
SELECT format('GRANT EXECUTE ON ALL FUNCTIONS IN SCHEMA public TO %I', :'app_user') \gexec

\connect postgres
