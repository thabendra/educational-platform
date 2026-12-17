-- The sample purge hello.purge-test (PLT-07) deletes old hello_ping rows, oldest first, in batches.
-- Every purge needs an index that starts with its time column, so a batch never reads the whole table
-- (purge_registry_rule; PurgeChecks.assertIndexed checks it in HelloJobsTest).
CREATE INDEX hello_ping_created_at_idx ON hello_ping (created_at);
