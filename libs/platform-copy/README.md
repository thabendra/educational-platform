# libs/platform-copy

**Read-only copies** of another service's data (PLT-06, §8.3, §7.1). Engagement and Chat keep `user_copy` and
`video_copy`, Video keeps `vendor_copy`, so they can show a username or a channel name **without calling the
owner on every request**. The owner's events keep the copy up to date (within a minute, NFR-DI-09); a
**resync** from the owner's sync call fills an empty copy and repairs a drifted one.

```kotlin
dependencies { implementation(project(":libs:platform-copy")) }   // brings libs/platform-jobs (the lease)
```

With `libs/platform-starter`, Flyway then also reads `classpath:db/copy` (the trigger function, V0_4), and the
service gets `Copies`, `ResyncJobs`, the metrics and `POST /actuator/resync/{table}` on the management port.

| Part | What it does |
|------|--------------|
| `CopyTable` | The declaration of one copy table: its key, its **field groups** (columns from one source, each with its own version column), and its status column. Checked once, at start-up. |
| `Copies.apply(…)` | The version-checked upsert: `INSERT … ON CONFLICT (key) DO UPDATE … WHERE t.ver < EXCLUDED.ver`. Only a newer version changes the group; an older or repeated event changes nothing. Records the lag. |
| `Copies.markDeleted(…)` | Sets the status to `DELETED`, version-checked. The row stays (old content still shows the name). |
| `Copies.applyByColumn(…)` | A group keyed by another column (`video_copy`'s channel name, by `vendor_id`): updates every row of that vendor, never inserts. |
| `Copies.applyToRow(…)` | The same group for one row (the resync of one video). |
| `SyncSource` | What the feature spec writes: one call to the owner's `List…ForSync`, mapped to rows. |
| `ResyncJobs.create(table, source)` | The resync job of one copy, declared as a bean: runs **at start-up when the copy is empty**, **weekly**, and **on demand**. |
| `ResyncJob` | Pages through the owner (`after_id`, `page_size`), one transaction per page, a pause between pages, on one pod at a time (the PLT-07 lease `<service>.resync-<table>`). Same version-checked writes as the events, so it never overwrites a newer event, and it never deletes. |
| `ResyncEndpoint` | `POST /actuator/resync/{table}`, management port only. |
| `db/copy/V0_4__sparta_copy_set_updated_at.sql` | `sparta_copy_set_updated_at()`: a copy's trigger only sets `updated_at` (copies have one version per group, not the common `version` rule). |

## How to use it: `user_copy` in Engagement (ENG-01)

**1. The table**, in the service's own migration (`db/migration`):
```sql
CREATE TABLE user_copy (
    id         uuid        PRIMARY KEY,                 -- Account's user id
    username   varchar(30),
    first_name varchar(60),
    last_name  varchar(60),
    role       varchar(16),
    version    bigint      NOT NULL DEFAULT 0,          -- the names group's version (Account's aggregateVersion)
    status     varchar(16),                             -- ACTIVE, SUSPENDED, DELETED …
    status_version bigint  NOT NULL DEFAULT 0,          -- the status group's version (also Account's)
    updated_at timestamptz NOT NULL DEFAULT now());
CREATE TRIGGER user_copy_set_updated_at BEFORE UPDATE ON user_copy
    FOR EACH ROW EXECUTE FUNCTION sparta_copy_set_updated_at();
```

**2. The declaration**, once:
```java
static final CopyTable USER_COPY = CopyTable.builder("user_copy").key("id")
        .group("user", "version", "username", "first_name", "last_name", "role")
        .group("status", "status_version", "status")
        .statusColumn("status")
        .build();
```
Why two groups from one source: **a group is written whole**, every column every time, but no Account event
carries everything. `account.renamed` has the names and no status; `account.suspended` has the status and no
names. With one group, a rename would have to guess the status. Two groups, both versioned with Account's
`aggregateVersion`, let each event write only what it knows, and a late older event still changes nothing.

**3. The listeners** (PLT-05): one `apply` per event, with the event's `aggregateVersion`:
```java
@SpartaListener(queue = "sparta-engagement--account-events", type = "account.renamed")
void onRenamed(Envelope envelope, AccountRenamed payload) {
    copies.apply(USER_COPY, "user", payload.userId(), Map.of(
            "username", payload.username(), "first_name", payload.firstName(), "last_name", payload.lastName(),
            "role", payload.role().name()),
            envelope.aggregateVersion(), envelope.occurredAt());
}

@SpartaListener(queue = "sparta-engagement--account-events", type = "account.suspended")
void onSuspended(Envelope envelope, AccountSuspended payload) {
    copies.apply(USER_COPY, "status", payload.userId(), Map.of("status", "SUSPENDED"),
            envelope.aggregateVersion(), envelope.occurredAt());
}

@SpartaListener(queue = "sparta-engagement--account-events", type = "account.removed")
void onRemoved(Envelope envelope, AccountRemoved payload) {
    copies.markDeleted(USER_COPY, "user", payload.userId(), envelope.aggregateVersion(), envelope.occurredAt());
}
```
A group is written whole: every column of the group, every time (a null value is allowed). `markDeleted` writes
the group that holds the status column.

**4. The resync**: a `SyncSource` around the owner's sync call, and the job as a bean:
```java
@Bean
ResyncJob userCopyResync(ResyncJobs resyncs, AccountSyncServiceGrpc.AccountSyncServiceBlockingStub account) {
    return resyncs.create(USER_COPY, (afterId, pageSize) -> {
        AccountSyncPage page = account.listAccountsForSync(
                SyncPageRequest.newBuilder().setAfterId(afterId).setPageSize(pageSize).build());
        List<SyncPage.Row> rows = new ArrayList<>();
        for (AccountSyncItem item : page.getItemsList()) {   // one row per group: the item has both
            UUID id = UUID.fromString(item.getUserId());
            rows.add(new SyncPage.Row("user", id, Map.of("username", item.getUsername(),
                    "first_name", item.getFirstName(), "last_name", item.getLastName(),
                    "role", item.getRole().name()), item.getVersion()));
            rows.add(new SyncPage.Row("status", id, Map.of("status",
                    item.getStatus() == AccountStatus.REMOVED ? Copies.DELETED : item.getStatus().name()),
                    item.getVersion()));
        }
        return new SyncPage(rows, page.getNextAfterId());
    });
}
```
The stub uses the client policy of `contracts/proto/client-policies.yaml` (deadline and retries, PLT-02).

## Rules for every copy

- **Never written by the service itself**: only events and the resync write a copy. The owner stays the truth.
- **Readers never wait for a copy.** Groups arrive in any order and at different times (a video can arrive
  before its vendor's name; a new user's first request can come before `account.created` is applied). Read
  copies with a `LEFT JOIN` and show a placeholder for a missing row or a NULL column; it fills within a minute.
  When a decision must be exact (may this user do this now?), ask the owner (gRPC), don't use the copy.
- **One version column per group, from that group's source.** Never compare versions of two sources.
- **No email in a copy, ever** (NFR-PR-01): `CopyTable` refuses a column with `email` in its name, and the sync
  replies have none (`SyncContractTest`, AC-13).
- **Deletions only come through events.** The resync adds and updates rows; it never removes one the owner no
  longer returns.
- **Every copied column has a source in both writers**: a field of the owner's events and a field of its sync item
  (`SyncContractTest` checks the spec's copy tables). Adding a copied column means adding it to both.

## Running a resync by hand

```bash
kubectl -n sparta port-forward deploy/engagement 8081
curl -X POST localhost:8081/actuator/resync/user_copy   # 202 started · 409 JOB_RUNNING · 404 NOT_FOUND · 503
curl localhost:8081/actuator/jobs                       # engagement.resync-user-copy: cron, last success/failure
```

The POST takes the lease before it answers, so 202 means this pod really runs it, and a second call while it runs
(on any pod) gets 409.

## Metrics and logs

| Metric | Meaning |
|--------|---------|
| `copy_apply_total{table,group,result=applied\|stale}` | Events applied, or ignored as older (events only, not the resync). |
| `copy_apply_lag_seconds{table}` | From the event's `occurredAt` to the change (percentiles). Alert: p95 above `shared.copy.lag-alert-sec` for 5 minutes. |
| `copy_resync_rows_total{table,result=applied\|stale}` | Resync rows written, or already up to date. |
| `copy_resync_last_success_timestamp{table}` | From `job_lock`, the same on every pod. Alert: no successful resync for 8 days. |

Logs: `copy.resync_started` (table, reason = empty, weekly or manual), `copy.resync_finished` (read, applied,
stale, durationMs), `copy.resync_failed` WARN (table, page, error). When the owner is down the run stops; the
pages before stay applied, and the next run starts again from the first page.

## Settings

From `contracts/config/config-catalogue.yaml`; each can be overridden with its environment variable.

| Setting | Default |
|---------|---------|
| `sparta.copy.resync-page-size` | 500 (1 to 1000) |
| `sparta.copy.resync-pause-ms` | 50 (between pages) |
| `sparta.copy.resync-weekly-cron` | `0 0 3 * * SUN` (UTC) |
| `sparta.copy.lag-alert-sec` | 60 (the lag alert, PLT-17) |

A full resync of 10,000 rows with these settings takes about 12 s (target ≤ 2 min, `ResyncAtStartUpTest`).
