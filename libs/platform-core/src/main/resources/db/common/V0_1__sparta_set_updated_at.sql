-- Shared by every SPARTA service (PLT-03, §8.3, A-29). Flyway reads db/common before the service's own
-- db/migration, and library migrations (V0_1 ... V0_6) always come before a service's V1.
--
-- Every changing table switches it on with:
--   CREATE TRIGGER <table>_set_updated_at BEFORE UPDATE ON <table>
--     FOR EACH ROW EXECUTE FUNCTION sparta_set_updated_at();
--
-- 1. An UPDATE that does not raise version is refused (SQLSTATE P0001), so a native UPDATE that forgets
--    "version = version + 1" fails at once instead of silently breaking the edit-conflict check.
-- 2. updated_at is set here, never by the application.
CREATE OR REPLACE FUNCTION sparta_set_updated_at() RETURNS trigger
    LANGUAGE plpgsql
AS $$
BEGIN
    IF NEW.version <= OLD.version THEN
        RAISE EXCEPTION 'version not raised on %', TG_TABLE_NAME USING ERRCODE = 'P0001';
    END IF;
    NEW.updated_at := now();
    RETURN NEW;
END;
$$;
