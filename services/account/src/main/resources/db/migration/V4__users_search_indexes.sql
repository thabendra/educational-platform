-- The search of the Customers and Vendors pages (ACC-13, FR-CM-02, FR-VM-02, NFR-PE-06): part of a name, username,
-- email or vendor name, ignoring capital letters, is lower(column) LIKE '%term%', which a trigram GIN index on the same
-- lower(...) expression answers. pg_trgm is already made by deploy/sql/bootstrap-databases.sql; IF NOT EXISTS keeps
-- this safe where it is not (the test databases).
CREATE EXTENSION IF NOT EXISTS pg_trgm;

CREATE INDEX users_name_trgm_idx ON users USING gin (lower(first_name || ' ' || last_name) gin_trgm_ops);
CREATE INDEX users_username_trgm_idx ON users USING gin (lower(username) gin_trgm_ops);
CREATE INDEX users_email_trgm_idx ON users USING gin (lower(email) gin_trgm_ops);
CREATE INDEX users_vendor_name_trgm_idx ON users USING gin (lower(vendor_name) gin_trgm_ops);
