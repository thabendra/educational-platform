# libs/platform-outbox

Events written **in the same transaction as the change**, then sent to SNS / SQS **at least once** by a relay on every
pod (PLT-04, A-15, §8.3: no dual write). For the services that send events: Account, Video, Engagement, Chat.

```kotlin
dependencies { implementation(project(":libs:platform-outbox")) }
```

With `libs/platform-starter`, that's all the setup. The service then gets:
- the `outbox` table (Flyway reads `classpath:db/outbox`)
- the writer
- the relay, started with the service
- the metrics
- two nightly purges (through `libs/platform-jobs`, which comes along)

## Writing an event

```java
@Transactional
void publish(Video video) {
    videos.save(video);
    outbox.add("topic:sparta-video-events", "video.published", 1, video.getId(), video.getVersion(), payload);
}   // both saved, or neither
```

- **Outside a transaction it throws** and writes nothing (`Propagation.MANDATORY`).
- **Payload:** at most `max-payload-bytes` (64 KB, else `IllegalStateException`, and the transaction rolls back). Only public data and ids, never an email address. It's never logged.
- **Destinations** (also checked by the table's CHECK):
  - `topic:sparta-<service>-events`: SNS. The body is the Envelope of `contracts/asyncapi/events.yaml`.
  - `queue:sparta-jobs`: SQS (Video only). The body is the job itself.
  - `email:<template>`: SES (Account's notice emails only, §5.6). The payload is `{"to": "...", "templateData": {...}}`.
- **What the writer adds itself:** `eventId` (a UUIDv7, returned), the `requestId` of the log context, and the request's trace (`traceparent`).
- The typed `add(EventType, ...)` comes with CON-01.

## How the relay works

| Step | What happens |
|------|--------------|
| Claim | One statement takes up to `batch-size` due rows, oldest first, with `FOR UPDATE SKIP LOCKED`, and moves their `next_attempt_at` forward by `lease-sec` (the lease). Pods never take the same rows, and no lock is held while sending |
| Send | Rows are grouped by destination into calls of at most 10 messages and 256 KB (PublishBatch / SendMessageBatch; SES one email per call), all at once on virtual threads, each call with `publish-timeout-ms`. The answer is per row. A call that times out counts as refused, so its rows may be sent twice |
| Mark | One short transaction. Accepted rows get `published_at`. Refused rows get `attempts + 1`, `last_error` (500 characters; for SES only its error code, never the address) and their next try |
| Next poll | Nothing due: `poll-interval-ms`. **Every row refused: `retry-backoff-max-ms`** (the broker is probably down, so don't hammer it). A full batch: at once (catch-up). Otherwise: `poll-interval-ms` |

- **Retries:** events wait 200 ms, doubling to 5 s, **forever**. Emails wait 1, 5 and 30 minutes, then hourly; after `email-give-up-hours` (24 h) they get `failed_at` and `outbox.email_failed` is logged.
- **A pod that dies after sending but before marking:** its rows' lease runs out and another pod sends them again. Listeners drop duplicates by `eventId` (PLT-05).
- **Order:** not guaranteed. Listeners apply only newer `aggregateVersion` values.
- **Shutdown:** the relay stops first. The running batch is sent and marked; no new batch is taken.
- **Switch it off:** `sparta.outbox.enabled=false` turns the relay off on a pod.

## Message format

| | Topic | Queue |
|---|---|---|
| Body | Envelope: `eventId, type, schemaVersion, occurredAt, aggregateId, aggregateVersion, requestId, payload` | the payload only |
| Attributes | `type`, `schemaVersion` (Number), `eventId`, `traceparent` | the same |

- **Raw delivery:** subscriptions of listening queues need `RawMessageDelivery=true` (PLT-12), or SNS wraps the Envelope in its own JSON.
- **Tracing:** the relay continues the request's trace with a `publish <destination>` span and sends that span's `traceparent`, so one trace shows request → outbox → broker → listener.
- **Note for PLT-08:** keep the OpenTelemetry agent's own messaging propagation for the AWS SDK **off** (the default), or it would replace this `traceparent` with the relay thread's trace.

## Clean-up (nightly, through PLT-07)

| Job | Deletes |
|-----|---------|
| `<service>.purge-outbox` | published rows older than `published-retention-days` (7). Unpublished rows never |
| `<service>.purge-failed-emails` | given-up email rows older than the same retention. They hold an address, so they're never kept forever (NFR-PR-02) |

## Metrics (Prometheus) and alerts (PLT-17)

| Metric | Meaning |
|--------|---------|
| `outbox_unpublished_rows{kind=event\|email}` | rows waiting, read from the database at a scrape (the same on every pod; no value while the database is down) |
| `outbox_oldest_unpublished_age_seconds{kind}` | how long the oldest waiting row has waited. **Alert: `kind="event"` above `alert-age-sec` (60 s) for 2 minutes.** Emails wait hours by design |
| `outbox_publish_total{destination, result=ok\|failed}` | rows the broker accepted or refused |
| `outbox_publish_seconds{destination}` | each call to SNS, SQS or SES |
| `outbox_email_failed_total` | email rows given up (the email-failed alert) |

Logs: `outbox.relay_started`; `outbox.publish_failed` (at most once per row per minute); `outbox.poll_failed` (database errors, at most once a minute); `outbox.email_failed`. Payloads and addresses are never logged.

## Settings

All from `contracts/config/config-catalogue.yaml`; each can be overridden with its environment variable.

| Setting | Default |
|---------|---------|
| `sparta.outbox.poll-interval-ms` | 200 |
| `sparta.outbox.batch-size` | 100 |
| `sparta.outbox.publish-timeout-ms` | 2000 (must be less than the lease) |
| `sparta.outbox.lease-sec` | 30 |
| `sparta.outbox.retry-backoff-max-ms` | 5000 |
| `sparta.outbox.alert-age-sec` | 60 |
| `sparta.outbox.max-payload-bytes` | 65536 |
| `sparta.outbox.published-retention-days` | 7 |
| `sparta.outbox.email-retry-minutes` | 1, 5, 30, 60 (the last value repeats) |
| `sparta.outbox.email-give-up-hours` | 24 |

Environment facts (Helm values, never defaulted):
- `SPARTA_AWS_ACCOUNT_ID` (`000000000000` on LocalStack) is required; it's used to build topic ARNs and queue URLs.
- `SPARTA_EMAIL_FROM` is only needed by services that send emails. Without it, their email rows are refused with a reason that names it.
- Region, endpoint and keys come from `spring.cloud.aws.*`.

The relay never creates topics or queues; PLT-12 does.

## Tests

`./gradlew :libs:platform-outbox:test` (needs Docker: PostgreSQL and LocalStack).

`OutboxEndToEndTest` runs the library the way a service does: the real catalogue defaults, Flyway, the relay, and real SNS/SQS.

The spec's performance target (a 10,000-row backlog drains in 20 s or less with one relay) has its own task, run on a quiet machine:

```bash
./gradlew :libs:platform-outbox:performanceTest
```

It drains a small backlog first (not timed), so a cold LocalStack isn't what gets measured. On LocalStack in Docker on Windows it takes 16–20 s. Almost all of that is LocalStack answering each SNS call in 110–150 ms; the relay's own work is about 45 ms per batch of 100. It isn't part of `check`, because there its timing depended on everything else the build ran at the same time.

All SQL is in `src/main/resources/sql/outbox/*.sql`, never in the Java code.
