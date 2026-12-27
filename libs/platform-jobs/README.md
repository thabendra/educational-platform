# libs/platform-jobs

Scheduled work inside a service, run on **one pod at a time** (PLT-07, §6.3, §8.12, §9.2: no Kubernetes
CronJobs). Every pod has the scheduler; a lease row in the service's own `job_lock` table lets one pod run
each job. For services with a database (Account, Video, Engagement, Chat, Notification).

```kotlin
dependencies { implementation(project(":libs:platform-jobs")) }
```

That is all the setup. With `libs/platform-starter`, the service then gets the `job_lock` table (Flyway reads
`classpath:db/jobs`), the scheduler, the metrics and `/actuator/jobs` on the management port.

| Part | What it does |
|------|--------------|
| `JobLock` | The lease. Taken with one `INSERT … ON CONFLICT … WHERE locked_until < now()` (one winner, the others skip), renewed every `renew-every-sec` while the job runs, released at the end with `last_success_at` or `last_failure_at` + `last_error`. If the pod dies the lease runs out after `lease-sec`. Renew and release only touch the row while this run still holds it (`locked_by` and `locked_at`). Only the database's `now()` is used. |
| `@SpartaJob(name, cron)` | A scheduled method: `void x()` or `void x(JobContext ctx)`. |
| `PurgeJob.register(…)` | A plain purge, declared as a bean, run daily at `shared.purge.daily-cron`. |
| `PurgeRunner` | Deletes in batches of `batch-size` (one transaction each, oldest first through the time column's index, job statement timeout), pauses `pause-ms` between batches, stops when a batch is not full, after `max-run-minutes`, or when told to stop. |
| `JobScheduler` | Cron in **UTC**; a random start offset of 0 to min(`start-jitter-max-sec`, period / 10), none for jobs every minute or more often; each run on its own virtual thread; a failure never stops the schedule. On shutdown, waiting runs are dropped and running jobs stop after their current batch, within the shutdown grace time. |
| `JobMetrics` | `job_runs_total{job,result=ok\|failed\|skipped}`, `job_duration_seconds{job}`, `job_rows_deleted_total{job}`, `job_last_success_timestamp{job}` (read from `job_lock`, so the same on every pod; no value before the first success). |
| `JobsEndpoint` | `GET /actuator/jobs` and `POST /actuator/jobs/{name}/run`, management port only. |
| `db/jobs/V0_5__create_job_lock.sql` | The `job_lock` table. |
| `PurgeChecks` (test fixtures) | `assertIndexed` and `assertNewerRowsStay`, for each service's own purges. |

## Rules for every job

- **Safe to run late, twice or after a crash.** Work from the data ("rows older than 90 days"), never from
  what the last run did. A lease can't be 100% exclusive (a long pause can let a second pod in), and a
  crashed run is simply done again.
- **Long jobs check `ctx.shouldStop()` between batches**: it turns true on shutdown and when the lease was
  lost. Report rows with `ctx.reportProgress(n)`.
- **Names**: `service.lowercase-words` (`notification.purge-notices`), unique in the service. A wrong name,
  cron or method shape stops start-up.
- **Purges name a time column that has its own index** (the first column of an index). The extra condition
  is fixed SQL from the spec, never user input; it is put in brackets.

## How to use it

A scheduled method:

```java
@Component
class Recount {
    @SpartaJob(name = "engagement.recount", cron = "${sparta.engagement.recount.cron}")
    void run(JobContext ctx) {
        while (!ctx.shouldStop()) {
            int done = recountOneBatch();
            ctx.reportProgress(done);
            if (done == 0) {
                return;
            }
        }
    }
}
```

A purge (see `services/hello/HelloJobs.java`):

```java
@Bean
PurgeRegistration purgeNotices(@Value("${sparta.notification.notices.retention-days}") int days) {
    return PurgeJob.register("notification.purge-notices", "notices", "created_at", Duration.ofDays(days), "");
}
```

Plus a migration with the index, and one test that runs both checks on every purge of the service
(see `services/hello/src/test/.../HelloJobsTest.java`, `everyPurgeHasAnIndexAndKeepsNewerRows`):

```java
PurgeChecks.assertIndexed(jdbc, purge);
PurgeChecks.assertNewerRowsStay(jdbc, purgeRunner, purge, age -> insertRowWithAge(age));
```

One pod at a time outside a schedule (the resync of PLT-06): `jobLock.tryRun("engagement.resync-user-copy", this::resync)`.

## Running a job by hand

```bash
kubectl -n sparta port-forward deploy/hello 8081
curl localhost:8081/actuator/jobs                                 # every job: cron, last success/failure, runningOn
curl -X POST localhost:8081/actuator/jobs/hello.purge-test/run    # 202 started · 409 JOB_RUNNING · 404 NOT_FOUND
```

The POST takes the lease before it answers, so 202 means this pod really runs it. Send it without a body
(a `text/plain` Content-Type is refused with 415).

## Settings

From `contracts/config/config-catalogue.yaml`; each can be overridden with its environment variable.

| Setting | Default |
|---------|---------|
| `sparta.jobs.lease-sec` | 60 |
| `sparta.jobs.renew-every-sec` | 20 (must be less than the lease) |
| `sparta.jobs.start-jitter-max-sec` | 300 |
| `sparta.purge.batch-size` | 1000 |
| `sparta.purge.pause-ms` | 100 |
| `sparta.purge.daily-cron` | `0 0 2 * * *` (UTC) |
| `sparta.purge.max-run-minutes` | 60 |
| `sparta.service.job-statement-timeout-ms` | 60000 (PLT-01) |

The pod name in `job_lock.locked_by` is `HOSTNAME` (the pod name in Kubernetes).

## Alerts

The rule "`job_last_success_timestamp` older than 2 periods" belongs to PLT-17. That metric has no value
until a job's first success, so a job that has never worked shows only in
`job_runs_total{result="failed"}`: PLT-17 should alert on that too.

Tests: `./gradlew :libs:platform-jobs:test` (needs Docker for Testcontainers).
