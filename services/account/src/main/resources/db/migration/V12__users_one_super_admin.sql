-- Exactly one Super Admin (ACC-21, §8.15, FR-LI-07): two bootstrap Jobs at once can't both insert one. A removed one
-- (only ever by hand in the database, FR-PF-06) leaves room for a new one.
-- The spec's V10: V10 and V11 are taken (ACC-16, ACC-19), so this is the next free number.
CREATE UNIQUE INDEX users_one_super_admin_uk ON users (role) WHERE role = 'SUPER_ADMIN' AND status <> 'REMOVED';
