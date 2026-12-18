-- The relay's mark, accepted rows (PLT-04 main flow step 6): the broker took the message, so the row is done and
-- leaves the poll index. Only a row not yet published is touched, so a row is marked once even when its lease ran
-- out and another pod published it meanwhile.
UPDATE outbox
SET published_at = now()
WHERE id = :id
  AND published_at IS NULL
