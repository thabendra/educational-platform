-- The relay's mark, refused rows (PLT-04 main flow step 6): one more failed attempt, the reason (first 500
-- characters) and the next try after the row's backoff, on the database clock. A row is never dropped.
-- A row another pod already published is left alone.
UPDATE outbox
SET attempts        = attempts + 1,
    last_error      = left(:error, 500),
    next_attempt_at = now() + make_interval(secs => :retryAfterSeconds)
WHERE id = :id
  AND published_at IS NULL
