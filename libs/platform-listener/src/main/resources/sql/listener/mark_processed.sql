-- The first statement of a handler's transaction (PLT-05 main flow step 5): 1 row inserted = a new event, run the
-- handler; 0 rows = this consumer already handled it, skip. If another pod is inserting the same key right now, this
-- waits for it: when that one commits, this gets 0 rows; when it rolls back, this gets 1.
INSERT INTO processed_events (consumer, event_id, event_type)
VALUES (:consumer, :eventId, :eventType)
ON CONFLICT (consumer, event_id) DO NOTHING
