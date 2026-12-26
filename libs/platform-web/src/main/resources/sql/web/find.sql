-- Step 5 of the idempotent flow (CON-04): the record of a key that was used before.
SELECT request_hash, status, reply_status, reply_body::text AS reply_body
  FROM idempotency_record
 WHERE scope = :scope AND owner = :owner AND idem_key = :key
