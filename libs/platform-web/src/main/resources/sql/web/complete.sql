-- Step 4 of the idempotent flow (CON-04): the reply is stored in the operation's transaction, just before the commit.
UPDATE idempotency_record
   SET status = 'DONE', reply_status = :replyStatus, reply_body = CAST(:replyBody AS jsonb)
 WHERE scope = :scope AND owner = :owner AND idem_key = :key AND status = 'IN_PROGRESS'
