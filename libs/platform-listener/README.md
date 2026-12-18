# libs/platform-listener

The listener base of every service that receives events or jobs (PLT-05, §8.3): Video, Engagement, Chat, Notification
and the Worker. It receives messages from the service's SQS queues and runs the feature's handler **at most once per
event**. Events arrive at least once (PLT-04); the duplicate is skipped.

```kotlin
dependencies { implementation(project(":libs:platform-listener")) }
```

With `libs/platform-starter`, that's all the setup. The service then gets:
- the `processed_events` table (Flyway reads `classpath:db/listener`)
- one poller per queue it has handlers for
- the metrics
- the nightly purge (through `libs/platform-jobs`, which comes along)

## A complete handler

```java
@Component
class VideoNotices {

    private final NoticeRepository notices;
    private final SsePush sse;

    VideoNotices(NoticeRepository notices, SsePush sse) {
        this.notices = notices;
        this.sse = sse;
    }

    /** Runs at most once per eventId on this queue, inside the transaction the base opened. */
    @SpartaListener(queue = "sparta-notification--video-events", type = "video.published")
    void onPublished(Envelope envelope, VideoPublished payload) {
        log.info("new video for its subscribers");   // the log line carries requestId and eventId
        if (notices.existsNewerThan(payload.videoId(), envelope.aggregateVersion())) {
            return;                                   // order isn't guaranteed: apply only newer versions (§7.1)
        }
        Notice notice = notices.save(Notice.newVideo(payload.videoId(), payload.title()));
        // Outside the database: only after the commit, and safe to miss (the browser reloads on reconnect).
        AfterCommit.run(() -> sse.push(notice.userId(), notice));
    }
}

/** Until CON-01 generates the payload classes, any plain class (or JsonNode); unknown fields are ignored. */
record VideoPublished(UUID videoId, String title) { }
```

A job or result queue (the body is the message itself, no Envelope), whose handler is safe to repeat:

```java
@SpartaListener(queue = "sparta-results", type = "video.processed", dedupe = false)
void onResult(ProcessingResult result) {
    videos.markReady(result.videoId());   // UPDATE … WHERE status = 'PREPARING': repeating it changes nothing
}
```

### What the base does for each message

```
type + eventId from the message attributes → the handler for (queue, type)
body → Envelope + payload (lenient JSON)
log context: requestId, eventId · span "process <queue>", a child of the sender's trace
BEGIN
  INSERT INTO processed_events (consumer = queue, event_id) … ON CONFLICT DO NOTHING
    1 row → run the handler here · 0 rows → a duplicate: skip
COMMIT → after-commit work → delete the message from SQS
```

| What happens | The message | Log |
|---|---|---|
| handled, or a duplicate | deleted | DEBUG `listener.duplicate` for a duplicate |
| no handler for its type here | deleted | WARN `listener.no_handler` |
| the handler threw | **kept**: SQS gives it again after the visibility timeout (60 s) | WARN `listener.failed` (try n, error); on the last try (5) ERROR `listener.to_dlq`, then SQS moves it to the DLQ |
| it can't be read (no type/eventId, not JSON, a missing Envelope field) | **kept** → DLQ | ERROR `listener.broken` |
| the database is down | kept; after 3 in a row, polling pauses `pause-on-failure-sec` | WARN `listener.paused` |

## Rules for handlers

- **Never open your own transaction.** The base opens it; the processed row and your work commit together. When the handler throws, both roll back and the event is tried again.
- **Work outside the database goes through `AfterCommit.run`.** That means SSE, Redis or an email. It must be safe to miss or repeat. If it fails, the failure is only logged; the event stays handled.
- **Finish well within `handler-timeout-sec` (45 s).** After that the transaction rolls back, before SQS's 60 s visibility runs out. Split long work (e.g. 500 notices per message).
- **Order is not guaranteed.** Apply only newer `aggregateVersion` values.
- **`dedupe = false` only for handlers that are naturally safe to repeat.** That means versioned copies, or a conditional status update.
- **A queue and type must exist in `contracts/asyncapi/events.yaml` and the queue must be this service's (`x-consumer.service`).** Otherwise the service refuses to start, naming the method. One handler per (queue, type).

## Settings

From `contracts/config/config-catalogue.yaml`; each can be overridden with its environment variable. A queue's own
`x-consumer` batch size and concurrency in `events.yaml` win (events 10 / 5, jobs 1 / 1, results 10 / 2).

| Setting | Default |
|---------|---------|
| `sparta.listener.wait-time-sec` | 20 (long poll) |
| `sparta.listener.batch-size` | 10 |
| `sparta.listener.concurrency` | 5 |
| `sparta.listener.handler-timeout-sec` | 45 |
| `sparta.listener.stop-timeout-sec` | 15 |
| `sparta.listener.pause-on-failure-sec` | 10 |
| `sparta.processed-events.retention-days` | 15 (SQS keeps a message at most 14 days) |
| `sparta.observability.trace-link-after-sec` | 300 (older events start a new trace with a link) |

Environment facts and AWS settings:
- `SPARTA_AWS_ACCOUNT_ID` (`000000000000` on LocalStack) is required when the service has handlers; it's used to build queue URLs.
- Region, endpoint and keys come from `spring.cloud.aws.*`.
- The listener never creates queues; PLT-12 does, with raw delivery and a DLQ after 5 receives.

## Shutdown

The pollers stop first: receiving stops at once, and running handlers get `stop-timeout-sec` to finish. An unfinished
message isn't deleted, so it comes back to another pod.

## Clean-up and metrics

- **Purge:** `<service>.purge-processed-events` runs nightly (PLT-07) and deletes rows older than the retention, in batches.
- **`listener_messages_total{queue, type, result=ok|duplicate|failed|no_handler}`**
- **`listener_handle_seconds{queue, type}`:** reading + transaction + handler, as a histogram (p95 target 2 s).
- **Alerts:** any message in a DLQ, or the oldest message older than 5 minutes. These use SQS's own CloudWatch metrics (PLT-17).

## Tests

`./gradlew :libs:platform-listener:test` (needs Docker: PostgreSQL and LocalStack).

`ListenerEndToEndTest` runs PLT-04 and PLT-05 together: an `outbox.add` goes through the relay, SNS and SQS to a
handler, in a Spring Boot service with the catalogue defaults.

The spec's performance target (1,000 events through one queue at concurrency 5 in 30 s or less) has its own task:

```bash
./gradlew :libs:platform-listener:performanceTest
```

On LocalStack in Docker on Windows it takes 27–29 s.

All SQL is in `src/main/resources/sql/listener/*.sql`, never in the Java code.
