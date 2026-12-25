-- The trigger function of every copy table (PLT-06, §8.3). Services with copies add classpath:db/copy to their
-- Flyway locations; it runs after db/common (V0_1) and before the service's own V1, which creates the copy tables.
--
-- It sets updated_at only. PLT-03's sparta_set_updated_at() also refuses an update that doesn't raise the column
-- version, which a copy with two field groups can't promise: an update of its second group (subscribers_version,
-- channel_name_version) leaves version as it is. The version check of a copy is the upsert's WHERE instead.
--
-- Each copy table: CREATE TRIGGER <table>_set_updated_at BEFORE UPDATE ON <table>
--                  FOR EACH ROW EXECUTE FUNCTION sparta_copy_set_updated_at();
CREATE OR REPLACE FUNCTION sparta_copy_set_updated_at() RETURNS trigger
    LANGUAGE plpgsql
AS $$
BEGIN
    NEW.updated_at := now();
    RETURN NEW;
END;
$$;
