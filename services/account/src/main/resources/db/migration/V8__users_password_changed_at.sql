-- When the password last changed (ACC-10 reset, ACC-12 change, FR-FP-06, FR-PF-05): every refresh compares a
-- session's createdAt with it, and a session made before it ends (ACC-02's backstop), so a password change ends old
-- sessions even when their Redis clean-up was missed. NULL: never changed since the account was made.
-- The value is the app's clock in whole milliseconds, the unit of a session's createdAt (decision D44 a).
ALTER TABLE users ADD COLUMN password_changed_at timestamptz NULL;
