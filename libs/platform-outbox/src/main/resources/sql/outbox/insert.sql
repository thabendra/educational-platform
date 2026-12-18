-- Outbox.add (PLT-04 main flow step 2): one event row, inside the caller's transaction. Nothing is sent here.
-- occurred_at, attempts and next_attempt_at take their defaults (the database clock), so the relay may send
-- the row as soon as the transaction commits.
INSERT INTO outbox (id, destination, type, schema_version, aggregate_id, aggregate_version,
                    request_id, traceparent, payload)
VALUES (:id, :destination, :type, :schemaVersion, :aggregateId, :aggregateVersion,
        :requestId, :traceparent, CAST(:payload AS jsonb))
