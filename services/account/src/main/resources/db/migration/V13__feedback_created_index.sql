-- The 1-year feedback purge (ACC-23, decision D113 a) finds its batches, the oldest rows first, through an index that
-- starts with created_at. feedback_new_idx covers only NEW items and feedback_status_created_idx starts with status,
-- so a REVIEWED item, most of them, would otherwise be found by reading the whole table.
CREATE INDEX feedback_created_idx ON feedback (created_at);
