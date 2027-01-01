# video

The Video service: vendors' videos, from the upload to the published stream, and what customers watch (§5, §8.7,
§8.8). It owns the video tables and keeps read-only copies of what other services own: the vendors' channel names,
status and content rights from Account (`vendor_copy`, VID-01) and the subscriber counts from Engagement (VID-19).
Made from the PLT-01 template (`deploy/scripts/new-service.sh video`).

## Its specs

- `sparta-spec/backend/04-video/VID-01-vendor-copy-listener.yml`: the service from the template, and
  `vendor_copy` with its listener, resync and signals (below).
- `VID-02-upload-start-credential.yml`: start an upload (`POST /v1/uploads`), the `videos` and `uploads` tables,
  the upload credential, and gRPC `HasActiveUpload` for Account (below).
- `VID-03-upload-part-urls.yml`: the part URLs and the upload's state, and the ended credentials (below).
- `VID-04-upload-complete.yml`: complete, `processing_jobs` and the first two outbox messages (below).
- `VID-05-upload-pause-resume-cancel.yml`: pause, resume and cancel (below).
- `VID-06-upload-sweeper.yml`: the sweeper and the vendor's suspension or removal (below).
- `VID-07-processing-dispatch-results.yml`: the Worker's results and the videos' sync pages (below).
- `VID-08-vendor-video-list.yml`: the vendor's own list and its suggestions (below).
- VID-09: later.
- `VID-10-watch-stream-access.yml`: the watch page's data and the stream cookies (below).
- `VID-11-resume-history.yml`: resume points and the History list (below).
- `VID-12-views.yml`: view counting (below).
- `VID-13-home-latest-cache.yml`: Latest videos with its cache (below).
- `VID-14-subscriptions-feed.yml`: From your subscriptions and See all (below).
- `VID-15-search-channel-page.yml`: search and the channel page (below).
- VID-16 to VID-20: later.

## How to run it locally

```bash
# The local environment first (deploy/local/scripts/up.sh: PostgreSQL with the video database), then, from the
# repository root:
SPRING_DATASOURCE_PASSWORD=<local password> ./gradlew :services:video:bootRun
curl localhost:8081/actuator/health/readiness
```

Tests: `./gradlew :services:video:check` (needs Docker for Testcontainers): tests, coverage ≥ 70 %, the migration
upgrade test and locked versions (see `libs/platform-starter/README.md`, Build gates).

Image: `docker build -f deploy/docker/Dockerfile.service --build-arg SERVICE=video --build-arg GIT_COMMIT=$(git rev-parse HEAD) -t sparta/video:$(git rev-parse HEAD) .`

On kind: `deploy/local/scripts/deploy.sh video` (builds the image, runs the Flyway Job, then the pods).

On Kubernetes (`chart/values.yaml`): its own database `video` (the migration Job runs before each deploy, with the
migration user; the pods use `video_app`), its own Redis (`sparta-redis-video` on kind: the upload
credentials, VID-02), priority `sparta-standard`, and the default autoscaler
(2 to 4 pods at 70 % CPU; one pod locally).

Smoke tests (`smoke/smoke.sh`, run by `deploy/ci/service-smoke.sh` after the deploy on kind): Video's only API so far
is the upload (VID-02 to VID-06), which needs a vendor behind the gateway or an upload credential, so they still run
on the management port (`svc/video-management`, the script's `# smoke-port: management` line): live,
ready (the database answers and the migrations ran), `/actuator/info`, no other endpoint open there, and the vendor
copy's resync: started (202, or 409 while the start-up run goes), then `/actuator/jobs` shows its last success,
which needs the gRPC call to Account through the mesh.

## The vendor copy (VID-01)

```
Account ─ account.* ─▶ SNS sparta-account-events ─▶ SQS sparta-video--account-events ─▶ VendorCopyListener
  (dedupe off: every write is version-checked)  role ≠ VENDOR → nothing (handled)
  account.created          name {channel_name} + status INVITED       (Account creates every vendor INVITED)
  account.renamed          name                                       → VendorSignals.Renamed   (if it changed)
  account.suspended        status SUSPENDED                           → VendorSignals.Suspended (if it changed)
  account.reactivated      status ACTIVE (also a vendor's first accept: INVITED → ACTIVE)
  account.removed          status DELETED (markDeleted: the row and name stay) → VendorSignals.Removed
  account.content_rights_accepted   rights {rights_accepted true}
  each: Copies.apply(vendor_copy, group, vendorId, values, aggregateVersion + 1)   only a newer version writes
VendorSync: start-up when empty · weekly · POST /actuator/resync/vendor_copy (management port)
  AccountSyncService/ListAccountsForSync (caller video: 5 s, 3 tries, RETRY_LATER), pages of 500
  per vendor 3 rows (name, status, rights) at item.version + 1 · customers and the Super Admin left out
```

- `vendor_copy` (V1): one field group per thing an event carries, each with its own version: `name`
  (`channel_name`, `name_version`), `status` (`status_version`), `rights` (`rights_accepted`, `rights_version`), and
  Engagement's `subscribers` (`subs_version`, VID-19). A group is always written whole, and no event carries all of
  them, so one group would make a rename guess the status. The spec's single name group is split like every copy.
- **Versions are Account's plus 1** (`VendorCopy.version`), in the events and the resync alike. Account starts a row
  at version 0 (`account.created` carries 0), while a copy's versions start at 1 (PLT-06; the columns default to 0
  and only a newer version writes). The same 1 everywhere keeps every order.
- Status: INVITED, ACTIVE, SUSPENDED as Account has them; a removed vendor is DELETED, and its row stays (old content
  still shows the name). Channel and search queries filter DELETED out (FR-HF-06); a suspended vendor's stay (E-4).
  The trigram index `vendor_copy_channel_name_trgm_idx` is for the channel search (VID-15).
- Signals (`VendorSignals`), published in the event's transaction only when the copy changed: later specs take them
  with `@TransactionalEventListener`, `Renamed` after the commit (VID-13's feed key), `Suspended` and `Removed`
  before it (VID-06, VID-18: their work commits with the copy; a failure rolls both back and the event comes again).
- Readers never wait for the copy: a vendor not copied yet shows a placeholder and fills within a minute. The resync
  never deletes; deletions only come through `account.removed`.
- The chart's Flyway Job (migrate-only mode) builds neither the listener nor the resync: the platform libraries they
  need are off there (`MigrateOnlyTest`).
- Metrics (PLT-06): `copy_apply_total{table=vendor_copy,group,result}`, `copy_apply_lag_seconds`,
  `copy_resync_rows_total`, `copy_resync_last_success_timestamp`; and the listener's (PLT-05).

## Settings it reads

Every service reads the shared `sparta.service.*` settings (ports, timeouts, pool size) from
`contracts/config/config-catalogue.yaml`. Video's own settings are the catalogue's `video.*` (as `sparta.video.*`);
none is read yet: each spec binds the ones it uses. The vendor copy reads the platform's `sparta.copy.*` (resync page
size 500, pause 50 ms, weekly cron Sunday 03:00 UTC) and the listener's `sparta.listener.*`; the queue URLs need
`SPARTA_AWS_ACCOUNT_ID` (set for every service in `deploy/helm/values/local.yaml`): without it Video does not start.

| Setting | Environment variable | Default | Used for |
|---------|----------------------|---------|----------|
| —       | —                    | —       | —        |

Secrets (environment variables from the Kubernetes Secret `video-db`, never in files): `SPRING_DATASOURCE_USERNAME`,
`SPRING_DATASOURCE_PASSWORD`.

## Contracts it serves and calls

- Serves: `grpc.health.v1` Health/Check. The video REST, GraphQL and gRPC contracts come with VID-02 onwards.
- Receives: `account.created`, `renamed`, `suspended`, `reactivated`, `removed`, `content_rights_accepted` on
  `sparta-video--account-events` (`contracts/asyncapi/events.yaml`; DLQ after 5 tries).
- Calls: Account `AccountSyncService/ListAccountsForSync` (VID-01's resync), with caller video's policy in
  `contracts/proto/client-policies.yaml`.

## Owner

Video (VID specs).

## Start an upload (VID-02)

```
POST /v1/uploads  (gateway: X-User-Id, X-Role; Idempotency-Key required; 10 a minute per user)
  not VENDOR → 403 · vendor_copy not ACTIVE → FORBIDDEN · rights not accepted → CONTENT_RIGHTS_NOT_ACCEPTED
  UploadRules: title, description, file (MP4, ≤ 4 GB, an accepted height, landscape), thumbnail (JPG/PNG ≤ 2 MB)
  ── one transaction with the idempotency record ──────────────────────────────────────────────
  vendor lock → an upload running? UPLOAD_IN_PROGRESS → same title/description key? DUPLICATE_* {videoId, title}
  S3 CreateMultipartUpload raw/{videoId}/source.mp4 → credential in Redis upcred:{sha256} → INSERT videos, uploads
  presigned PUT raw/{videoId}/thumbnail.{jpg|png} (Content-Type and Content-Length signed) → 201 UploadStarted
  not committed, for any reason after S3 → abort the S3 upload, delete the credential
gRPC VideoLookupService/HasActiveUpload(vendorId) → active while an uploads row exists (Account: logout, password)
```

- Keys: the title and description in lower case with every space removed, counted only over UPLOADING, PREPARING,
  AVAILABLE and DELETE_FAILED videos (`videos_title_uk`, `videos_description_uk`). The description's index is on
  `md5(description_key)`: a 5,000-character key can be 15 KB, above a btree entry's 2.7 KB.
- The credential: 256 random bits, sent once in the 201 (and in the stored idempotency reply). Only its SHA-256 is
  kept, in Redis and in `uploads.credential_hash`; its idle life is 900 s, never past 24 h. Never logged, nor are the
  presigned URLs.
- S3 (`video.s3.*`): 2 s per attempt, 2 attempts, then 503 SERVICE_UNAVAILABLE. A failed abort is a WARN
  (`upload.abort_failed`): the bucket's lifecycle rule ends unfinished uploads after a day. On kind S3 is LocalStack,
  path style (`deploy/helm/values/local.yaml`).
- Metrics: `video_upload_started_total{result=started|<error code>}`, `video_uploads_in_progress` (counted every
  60 s). Log: `upload.started` (videoId, uploadId, vendorId, sizeBytes, height).
- The Flyway Job (migrate-only mode) builds none of it (`MigrateOnlyTest`).

## Part URLs and the upload's state (VID-03)

```
X-Upload-Token (never the JWT: an upload survives a logout)  ─▶  UploadAccess
  Redis credential_touch   missing / another upload's / 24 h old → 401 UPLOAD_CREDENTIAL_INVALID
                           ended (COMPLETED, CANCELLED, ENDED: 600 s, never extended) → only the result again
                           else extended to 900 s (part URLs, resume), never past 24 h
  uploads row              there → running · gone, video UPLOAD_ENDED → ended · gone, other → completed
POST /v1/uploads/{id}/part-urls  {parts: 1..4 of {partNumber, sizeBytes}}
  ended → 410 UPLOAD_ENDED · gone → 404 · paused by hand → 409 UPLOAD_NOT_ACTIVE
  rules: numbers 1..10000, none twice; 5..50 MiB, at most the file; one smaller part, as the request's highest
  presigned UploadPart per part (Content-Length signed, 900 s) · last_activity_at = now (the 10-minute heartbeat)
GET /v1/uploads/{id}   running: S3 ListParts → UPLOADING | PAUSED, bytesStored, partsStored [numbers], autoDeleteAt
                       ended: COMPLETED (bytesStored = the file) | CANCELLED | ENDED, without S3
```

- `credential_end` (Lua) marks a credential ended; complete (VID-04), cancel (VID-05) and the sweeper (VID-06) call
  it. The first end stays.
- Metric: `video_part_urls_total` (URLs handed out). The URLs and the credential are never logged.

## Complete (VID-04)

```
POST /v1/uploads/{id}/complete   X-Upload-Token, {parts: [{partNumber, etag, sizeBytes}, …]}
  credential ended COMPLETED, or row gone after a crash → 202 again (no S3, no second job)
  ended CANCELLED / ENDED → 410 · paused → 409 · shape → 400 FIELD_INVALID
  S3 ListParts vs the list: 1..n, same ETag and size, all but the last ≥ 5 MiB, sum = file size
     → else 400 PARTS_MISMATCH {details.part: the one to send again}
  S3 CompleteMultipartUpload (10 s per attempt)   ── no such upload but source.mp4 has the size → skip (D135)
  one transaction: videos UPLOADING → PREPARING (only from UPLOADING, else 410) · delete uploads row
                   processing_jobs attempt 1 QUEUED · outbox process.video → queue sparta-jobs (the Worker)
                                                    · outbox video.upload_completed → topic sparta-video-events
  after commit: credential_end COMPLETED (10 min) → 202 {videoId, status: PREPARING}
```

- The relay sends the outbox rows later (`platform-outbox`, PLT-04): the vendor never waits for SQS or SNS. The outbox
  also brings its two nightly purge jobs.
- Metric: `video_upload_completed_total{result}` (completed, repeated, or the refusal's code). Log: `upload.completed`
  with videoId, uploadId, parts, requestId.

## Pause, resume and cancel (VID-05)

```
POST …/pause    paused once (a repeat keeps paused_at); the credential lives 20 min → 200 UploadState PAUSED
POST …/resume   no pause, activity now; the credential back to 15 min → 200 UPLOADING, partsStored from ListParts
                (also after a network loss: the browser never called pause)
DELETE …        one transaction: videos UPLOADING → UPLOAD_ENDED (only from UPLOADING) + delete the uploads row
                then S3 abort (3 attempts) + the raw thumbnail (failures logged only) + credential ended CANCELLED
                → 202 CANCELLED · sweeper first → 202 ENDED · complete first → 409 INVALID_STATE (nothing deleted)
after the end   pause / resume → 410 UPLOAD_ENDED · cancel again → the same 202
```

- No notification. Metric: `video_upload_ended_total{reason=cancel}`. Log: `upload.cancelled`.

## The upload sweeper (VID-06)

```
job video.upload-sweeper   cron from video.upload.sweeper-interval-sec (60 → 0 * * * * *), one pod, no start delay
  uploads to end (oldest first, 100 a batch):
    manual pause > 20 min   → MANUAL_PAUSE_20_MIN   ┐ outbox video.upload_auto_deleted (Notification, list only)
    silent > 10 min         → NETWORK_10_MIN        ┘ credential ended ENDED (the browser hears 410)
    end_reason set          → vendor suspended / removed: no event, credential deleted
  each: one transaction (row deleted only while its rule still holds, then UPLOADING → UPLOAD_ENDED, the event)
        then UploadEnding (shared with cancel): S3 abort (3 attempts), raw thumbnail, the credential
account.suspended / account.removed (VID-01's signals, the event's transaction)
  → uploads.end_reason, credential deleted at once; the access check refuses the row; the next sweep ends it
```

- Metric: `video_upload_ended_total{reason=manual_pause|network|vendor_suspended|vendor_removed}`. Log: `upload.swept`.
- A resume or heartbeat that arrives just after the sweeper read the row wins: the delete checks the rule again.

## Processing results and the sync pages (VID-07)

```
sparta-results ── processing.result (the Worker's plain payload, dedupe off; every change only from PREPARING)
  DONE      → AVAILABLE, published_at, ladder (1080p…), duration, size, card image · job DONE
              outbox video.published (channel name + version from vendor_copy) · after commit DEL feed:latest:p1
  REJECTED  → REJECTED + plain reason · job FAILED · video.rejected · after commit: streams/ + thumbnails/ go
              (the raw file stays until the vendor deletes the video)
  FAILED    → DELETING + FAILED's words · video.rejected · after commit: raw files (by key) + streams/ + thumbnails/
              → DELETED (tombstone), or DELETE_FAILED when S3 keeps failing
  late DONE for DELETING / DELETED → no change, no event; its streams/ and thumbnails/ go again
gRPC VideoSyncService/ListVideosForSync: AVAILABLE and DELETED videos in id order (page 500, at most 1000)
```

- Settings: `video.s3.media-bucket` (sparta-media). The S3 deletes have 3 attempts each.
- Metric: `video_processing_results_total{outcome}`. Logs: `video.published`, `video.rejected`,
  `processing.late_result`, `processing.result_ignored`.

## Watch data and stream access (VID-10)

```
GraphQL video(id) ── gRPC GetWatchVideo ──┐
                                          ├─ WatchAccess: CUSTOMER any AVAILABLE · VENDOR own only (else NOT_FOUND)
Browser ── POST /v1/videos/{id}/stream-access (gateway: CORS with credentials, 10/min/video)
                                          │  SUPER_ADMIN FORBIDDEN · not AVAILABLE 410 VIDEO_UNAVAILABLE
                                          ▼
StreamSigner: CloudFront policy <media>/streams/{id}/* for 60 s, signed with the mounted key
  → 3 cookies (Policy, Signature, Key-Pair-Id; Domain, Path=/streams/{id}/, Secure, HttpOnly, SameSite=Strict,
    Max-Age=60) + {manifests {hls, dash}, expiresInSec 60, renewAfterSec 40, qualities}
Redis: stream_start:{user}:{video} (SET NX, life 2 × duration, at least 1 h) · stream_viewers (last 90 s)
```

- The key: the Secret `video-cloudfront-key` (`sparta/video/cloudfront-key` on AWS), mounted at
  `video.stream.key-file` and read again every `video.secrets.refresh-sec`. Video doesn't start without a valid key;
  `deploy/local/scripts/up.sh` makes a local one. Locally there is no CDN: the cookies are host-only and the streams
  come from LocalStack's bucket.
- Settings: `video.stream.cookie-ttl-sec` (60), `video.stream.renew-after-sec` (40), `video.stream.cookie-domain`.
- Metrics: `video_stream_access_total{result}`, `video_active_viewers`. Logs: `stream.key_loaded`,
  `stream.key_refused`, `stream.start_not_recorded`. The key and the signature are never logged.

## Home: Latest videos (VID-13)

```
gRPC ListLatest (CUSTOMER) {first 0 = 12, 1–24; after}
  page 1, 12 cards ── L1 Caffeine 5 s (per pod, one load at a time)
                        └─ feed_get (Lua, Video Redis, ≤ 50 ms, breaker)
                             HIT < 10 s · STALE ≤ 60 s · REFRESH (stale + lock: rebuild in background)
                             BUILD (lock lock:feed:latest:p1, 3 s) → DB → feed_put (frees only its own lock)
                             WAIT → poll 50 ms up to 500 ms → DB
                        Redis down → DB (one query per pod per 5 s)
  later pages ── signed cursor (publishedAt, id) → DB "< (p, id)"
gRPC GetVideoCards {ids ≤ 100} → AVAILABLE cards in the order asked
Evictions: publish (VID-07), rename (after the copy's commit), delete (VID-16, VID-18)
```

- Settings: `video.home.page-size` (12), `video.feed.*` (l1-cache-sec 5, redis-fresh-sec 10, redis-keep-sec 60,
  lock-ttl-ms 3000, wait-poll-ms 50, wait-max-ms 500).
- Metric: `video_feed_cache_total{layer=l1|redis|db, result=hit|stale|build|wait|fallback}`.
- Logs: `feed.warm_failed`, `feed.evict_failed`, `feed.redis_write_failed`, `feed.refresh_failed`,
  `feed.build_failed`, `feed.value_unreadable` (all WARN).

## Deleting a video (VID-16)

```
POST /v1/videos/{videoId}/delete {reason?, reportToSuperAdmin}   VENDOR, own video, Idempotency-Key → 202 DELETING
  one transaction: AVAILABLE | PREPARING | REJECTED → DELETING (reason, reported) + delete_jobs row + video.deleted
  after the commit: the cached Latest page dropped
job video.delete-jobs (every 10 s, one pod; ≤ 10 rows a run, each FOR UPDATE SKIP LOCKED in its own transaction)
  raw/{id}/ files → streams/{id}/ + thumbnails/{id}/ (batches of 1,000) → CloudFront /streams/{id}/* /thumbnails/{id}/*
  ok:   watch_history + views rows deleted, DELETED (tombstone), row removed
  fail: attempts + 1, next try after 60 s, then 300 s; the 3rd → DELETE_FAILED (still hidden; delete-again, VID-17)
```

- Errors: another vendor's, unknown or no-UUID video NOT_FOUND; DELETING, DELETED, DELETE_FAILED, UPLOADING,
  UPLOAD_ENDED INVALID_STATE; reported without a reason, a reason over 500, or no `reportToSuperAdmin` FIELD_INVALID.
  A double click: one passes, the other gets INVALID_STATE; the same Idempotency-Key gets the same 202.
- Settings: `video.delete.max-attempts` (3), `video.delete.job-interval-sec` (10, must divide 60),
  `video.delete.retry-backoff-sec` ([60, 300]), `video.cdn.media-distribution-id` (empty = no CDN, as on kind; on
  AWS the media distribution: still to wire into the chart with the other AWS values).
- Metrics: `video_delete_jobs_pending` (rows in delete_jobs, counted every 60 s),
  `video_delete_total{result=done|retry|failed}`. Log: `video.delete_failed` (WARN: videoId, attempts, error).
  The reason is never logged.

## Retention jobs (VID-24)

```
daily at shared.purge.daily-cron (02:00 UTC), one pod each, batches of shared.purge.batch-size (1,000)
  video.purge-history          watch_history    last_watched_at > video.history.retention-days (90)        DELETE
  video.clear-old-positions    watch_history    last_watched_at > video.watch.resume-retention-days (7)    position NULL, played 0
  video.purge-views            views            last_counted_at > video.views.window-hours (24)            DELETE
  video.purge-processing-jobs  processing_jobs  created_at > video.retention.processing-jobs-days (30)     DELETE
```

- The three DELETEs are `PurgeJob` registrations (`retention/VideoJobs`); the positions job walks V10's partial
  index `watch_history_position_idx`, so cleared rows are never read again (D196 a).
- Kept: videos rows (tombstones) and vendor_copy. Metric: `job_rows_deleted_total{job}`; alert job-overdue.
- Run one now: `POST /actuator/jobs/video.purge-history/run` on the management port.

## Reported delete reasons (VID-23)

```
GraphQL reportedDeleteReasons (SUPER_ADMIN) ── VideoService/ListReportedDeleteReasons {page, page_size} ──▶ Video
  one read-only REPEATABLE READ transaction: the page and the total
  videos WHERE delete_reported (any status: DELETING, DELETE_FAILED, DELETED) ⟕ vendor_copy for the channel name
  newest deleted_at first (videos_reported_idx), id breaking ties
```

- Unreported reasons are never shown. A removed vendor keeps its name (the DELETED copy row); no copy gives "".
- Setting: `video.admin-list.page-size` (20, 1 to 100). Bad paging FIELD_INVALID. Reasons are never logged.

## The vendor's dashboard (VID-09)

```
GraphQL vendorDashboard (VENDOR) ── VideoService/GetVendorDashboard ──▶ Video, own data, no cache
  one read-only REPEATABLE READ transaction:
    totals: subscribers (copy) · AVAILABLE · PREPARING · DELETE_FAILED · views and likes of AVAILABLE only
    top:    the 5 most-viewed AVAILABLE videos (videos_top_views_idx), ties by id, as full MyVideo items
```

- A new vendor gets zeros and an empty list. Deleted videos never count.
- Setting: `video.dashboard.top-videos` (5, 1 to 20). Other roles FORBIDDEN, no user UNAUTHENTICATED.

## Raw file clean-up (VID-22)

```
job video.purge-raw (daily at shared.purge.daily-cron, 02:00 UTC, one pod)
  AVAILABLE, raw_deleted_at NULL, published more than 7 days ago (videos_raw_purge_idx, V9), 100 a batch, oldest first
  raw/{id}/source.mp4 + raw/{id}/thumbnail.(jpg|png) deleted (missing = deleted) → raw_deleted_at = now()
  a failed delete is passed over; the next day tries again
```

- REJECTED videos keep their raw file (CR-09); deleted ones lose it in VID-16's job.
- Setting: `video.raw.retention-days-after-available` (7). Metric: `job_rows_deleted_total{job=video.purge-raw}`.

## GetVendorStats for the Vendors page (VID-21)

```
GraphQL DataLoader ── VideoService/GetVendorStats {ids ≤ 100} (SUPER_ADMIN) ──▶ Video
  one query: unnest(ids) ⟕ vendor_copy.subscribers ⟕ count(videos AVAILABLE + PREPARING), at most 500 ms
  ◀── one item per asked id, in the order asked; 0 and 0 for an unknown id or one that is no UUID
```

- Every vendor counts, removed ones too. More than 100 ids: FIELD_INVALID `ids`; an empty list: an empty reply.
- Other roles FORBIDDEN, no user UNAUTHENTICATED; a database slower than 500 ms UNAVAILABLE (GraphQL shows "–").

## GetVideoSummary for Chat (VID-20)

```
Chat ── VideoLookupService/GetVideoSummary {id} (mesh, deadline 1 s, fails closed) ──▶ Video
  ◀── {id, vendorId, status, title, thumbnailUrl, version}   read from the database each time, at most 500 ms
```

- Chat adds only AVAILABLE videos to rooms; every other status is answered as it is (a video deleted a moment ago
  is DELETING). thumbnailUrl is "" while there is no card image.
- NOT_FOUND: an unknown id, an id that is no UUID, and an UPLOAD_ENDED upload (never a video; not in the proto's
  statuses). A database slower than 500 ms: UNAVAILABLE.

## Like and subscriber counts (VID-19)

```
Engagement ─ engagement.counts {itemType, itemId, likes, subscribers} (totals, every 5 s per item)
  ─▶ SNS sparta-engagement-events ─▶ SQS sparta-video--engagement-events (DLQ after 5) ─▶ CountsListener
  VIDEO   → videos.like_count, likes_version   (only a newer version; a DELETED or unknown video: nothing)
  CHANNEL → vendor_copy subscribers group       (a vendor not copied yet: a row with only subscribers, status NULL)
```

- Versions are Engagement's plus 1, as for every copy (a counter never changed is at 0). No dedupe table: a late or
  repeated total is older or equal and changes nothing.
- A negative total is refused (the message ends in the DLQ); an item type added later is skipped.
- Metric: `copy_apply_total{table=videos|vendor_copy, group=likes|subscribers, result=applied|stale}`.

## A removed vendor's videos (VID-18)

```
account.removed → the copy DELETED → VendorSignals.Removed (before commit, the same transaction)
  every AVAILABLE | PREPARING | REJECTED | DELETE_FAILED video → DELETING, reason "Channel removed", not reported
  + a delete_jobs row and a video.deleted each;  VID-06 ends the uploads on the same signal
  after the commit: the cached Latest page dropped;  then VID-16's job (10 a run: 200 videos in about 3–4 min)
```

- A repeated account.removed sends no signal (the copy didn't change) and would find nothing to change.
- Metric: `video_vendor_removed_videos_total`. Log: `vendor.videos_removed` (INFO: vendorId, count).

## Delete again (VID-17)

```
POST /v1/videos/{videoId}/delete-again   VENDOR, own video, no body → 202 DELETING
  one transaction: DELETE_FAILED → DELETING + delete_jobs row (attempts 0, due now; a row still there is reset)
  then the job of VID-16; no second video.deleted (the listeners ran when it was first hidden)
```

- Errors: another vendor's, unknown or no-UUID video NOT_FOUND; any state but DELETE_FAILED INVALID_STATE (so a
  second press too: the contract has no Idempotency-Key). Log: `video.delete_again` (INFO, videoId).

## Search and channels (VID-15)

```
gRPC (CUSTOMER), only vendors whose copy is ACTIVE or SUSPENDED
  SearchSuggestions {text}  → ≤ 10 distinct titles, closest first (pg_trgm); empty text → none
  Search {text 1–100, page} → page 1: ≤ 3 channels by name; videos: title UNION channel name, newest first, cursor
  GetChannel {id}           → name, subscribers; unknown / removed / invited / no id → NOT_FOUND
  ListChannelVideos         → the channel's AVAILABLE videos, 12 a page, cursor tied to the channel
  GetChannels {ids ≤ 100}   → name, subscribers, available_video_count, in the order asked
```

- Settings: `video.search.suggestions-max` (10), `video.search.channels-max` (3), `video.home.page-size` (12).
- Metric: `video_search_total{kind=suggestions|search}`. The search text is never logged.

## Home: From your subscriptions (VID-14)

```
gRPC GetHomeFeed {first} (CUSTOMER)
  ├─ Latest's first page (VID-13)
  └─ (virtual thread, the call's context) Engagement GetSubscribedChannels → ≤ 1,000 channels
       → AVAILABLE videos of those channels, newest first, up to video.home.subscriptions-max (12) + 1
  any failure there, or nothing in 1.5 s → subscriptions [] (hidden); home has no error
gRPC ListSubscriptionFeed {first, after} (See all): the same videos by signed cursor; Engagement down → SERVICE_UNAVAILABLE
```

- Engagement call: `client-policies.yaml`, caller `video` (1 s, no retry, breaker, FAIL_OPEN). The tests' stand-in
  is `TestAccount.ENGAGEMENT`.
- Setting: `video.home.subscriptions-max` (12). Metric: `video_home_subscriptions_total{result=shown|empty|hidden_error}`.
  Log: `home.subscriptions_unavailable` (WARN, at most once a minute per pod; never the channel ids).

## View counting (VID-12)

```
GraphQL recordView (CUSTOMER) ── gRPC RecordView {videoId, playedSec}
  AVAILABLE + duration (5 s cache) · stream_start (Redis; none → not counted)
  playedSec ≥ 0.75 × duration
  transaction: watch_history row FOR UPDATE
    playedSec ≤ played_s (0 after 7 days) + now − later(stream_start, last save) + 5 s
    played_s = 0 · views upsert (once per 24 h) · videos.view_count + 1 (AVAILABLE only)
  → {counted: true | false}
```

- Settings: `video.views.threshold` (0.75), `video.views.window-hours` (24).
- Metric: `video_views_total{counted}`. Log: `view.not_counted` (DEBUG, with the reason).

## Resume points and History (VID-11)

```
GraphQL (CUSTOMER) ── gRPC VideoService
  SavePosition      video AVAILABLE? (Caffeine, 5 s) · 0 ≤ position ≤ duration · stream_start (Redis)
                    → one upsert on watch_history (user, video): position (none if ended), finished,
                      played_s grows at most by the time since stream_start and the last save; last save wins
  GetWatchVideo     resumePositionSec (within 7 days, unfinished) · playedSec (0 after 7 days)
  ListHistory       AVAILABLE videos, newest first, 15 a page, signed cursor; search title or channel;
                    continueWatching = a position, unfinished, within 7 days
  RemoveHistoryEntry / ClearHistory (1,000 a batch) → {removed}; views and likes stay
```

- The cursor key: the Secret `video-cursor-key` (`sparta/video/cursor-key` on AWS), mounted as the file
  `sparta.cursor.current-key` in `/var/run/secrets/sparta/cursor-key/`, which `application.yml` imports.
  `deploy/local/scripts/up.sh` makes a local one. Read at start only (no rotation yet).
- Settings: `video.watch.resume-retention-days` (7), `video.history.page-size` (15).
- Metric: `video_position_saves_total`. Log: `stream.start_not_read`. The search text is never logged.

## The vendor's list (VID-08)

```
GraphQL myVideos / myVideoSuggestions (VENDOR)  ── gRPC VideoService (x-user-id, x-user-role; VENDOR again)
  ListMyVideos      my PREPARING, AVAILABLE, DELETE_FAILED, REJECTED videos, newest upload first
                    [title holds the search, any capitals] · page 1.., 20 rows unless asked (1 to 100) · page info
  MyVideoSuggestions up to 10 of my titles holding the text, closest first; blank text → none
```

- Settings: `video.my-videos.page-size` (20), `video.search.suggestions-max` (10), `video.media.base-url`
  (the card image's address = base + `/` + `thumbnails/{id}/1.jpg`; none while PREPARING).
- Errors: no user UNAUTHENTICATED, not a vendor FORBIDDEN; more than 100 characters, a negative page or more
  than 100 rows FIELD_INVALID.
