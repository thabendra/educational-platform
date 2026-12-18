-- The relay's claim (PLT-04 main flow step 4): one statement, so one short transaction that commits at once.
-- Takes up to :batchSize rows that are due, oldest first (ids are UUIDv7, which sort by time), and hides them
-- from every other pod for :leaseSeconds by moving next_attempt_at forward (the lease). Rows another pod is
-- claiming at this same moment are skipped, never waited for. No lock is held after this statement.
-- Failed email rows (failed_at set) are never polled again. Only the database clock is used.
WITH claimed AS (
    UPDATE outbox
    SET next_attempt_at = now() + make_interval(secs => :leaseSeconds)
    WHERE id IN (SELECT id
                 FROM outbox
                 WHERE published_at IS NULL
                   AND failed_at IS NULL
                   AND next_attempt_at <= now()
                 ORDER BY id
                 LIMIT :batchSize
                 FOR UPDATE SKIP LOCKED)
    RETURNING id, destination, type, schema_version, aggregate_id, aggregate_version,
              request_id, traceparent, payload::text AS payload, occurred_at, attempts
)
SELECT * FROM claimed ORDER BY id
