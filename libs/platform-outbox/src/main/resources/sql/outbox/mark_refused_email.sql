-- The relay's mark, refused email rows (PLT-04, §5.6): like mark_refused.sql, with the email wait (1, 5, 30 minutes,
-- then hourly), and one more rule: a row still refused :giveUpSeconds after it was written gets failed_at and is never
-- tried again (it leaves the poll index; the email-failed alert of PLT-17 fires). Event rows never use this file.
-- Only the database clock decides. Returns the rows given up now, for the outbox.email_failed log.
UPDATE outbox
SET attempts        = attempts + 1,
    last_error      = left(:error, 500),
    next_attempt_at = now() + make_interval(secs => :retryAfterSeconds),
    failed_at       = CASE WHEN now() >= occurred_at + make_interval(secs => :giveUpSeconds) THEN now() END
WHERE id = :id
  AND published_at IS NULL
  AND failed_at IS NULL
RETURNING id, failed_at IS NOT NULL AS given_up, attempts, destination
