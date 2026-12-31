# video

The Video service: vendors' videos, from the upload to the published stream, and what customers watch (§5, §8.7,
§8.8). It owns the video tables and keeps read-only copies of what other services own: the vendors' channel names,
status and content rights from Account (`vendor_copy`, VID-01) and the subscriber counts from Engagement (VID-19).
Made from the PLT-01 template (`deploy/scripts/new-service.sh video`).

## Its specs

- `sparta-spec/backend/04-video/VID-01-vendor-copy-listener.yml`: the service from the template, and
  `vendor_copy` with its listener, resync and signals (below).
- VID-02 to VID-20: later.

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

Smoke tests (`smoke/smoke.sh`, run by `deploy/ci/service-smoke.sh` after the deploy on kind): Video has no API yet,
so they run on the management port (`svc/video-management`, the script's `# smoke-port: management` line): live,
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
