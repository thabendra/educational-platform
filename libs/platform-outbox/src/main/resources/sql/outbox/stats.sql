-- The outbox gauges (PLT-04 observability): per kind (event or email), how many rows wait and how old the oldest
-- one is, in seconds, on the database clock. Waiting = not published and not given up: exactly the rows of the
-- partial index outbox_unpublished_idx, which stays small. Kinds with nothing waiting have no line.
SELECT CASE WHEN destination LIKE 'email:%' THEN 'email' ELSE 'event' END AS kind,
       count(*)                                                    AS waiting,
       EXTRACT(EPOCH FROM now() - min(occurred_at))::float8        AS oldest_age_seconds
FROM outbox
WHERE published_at IS NULL
  AND failed_at IS NULL
GROUP BY 1
