-- Step 3 of the idempotent flow (CON-04): 1 row inserted = a new request, run the operation; 0 rows = the key was
-- used before, read the row. If another request is inserting the same key right now, this waits for it: when that one
-- commits, this gets 0 rows; when it rolls back, this gets 1; past the statement timeout (5 s) it is cancelled.
INSERT INTO idempotency_record (scope, owner, idem_key, request_hash, status)
VALUES (:scope, :owner, :key, :requestHash, 'IN_PROGRESS')
ON CONFLICT (scope, owner, idem_key) DO NOTHING
