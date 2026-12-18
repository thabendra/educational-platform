-- The relay's mark, accepted rows (PLT-04 main flow step 6): the broker took the messages, so the rows are done and
-- leave the poll index. One statement for the whole batch (:ids is expanded to one placeholder per row, at most
-- shared.outbox.batch-size). Only rows not yet published are touched, so a row is marked once even when its lease ran
-- out and another pod published it meanwhile.
UPDATE outbox
SET published_at = now()
WHERE id IN (:ids)
  AND published_at IS NULL
