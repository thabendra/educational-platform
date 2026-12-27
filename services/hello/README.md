# hello

## What the service does

The sample service that proves the PLT-01 service template works. It has no business features.
It keeps one test table, `hello_ping`, and has one endpoint for each platform behaviour the
acceptance criteria check. `hello_ping` also shows the PLT-03 data rules every service copies:
`HelloPing` extends `BaseEntity`, ids come from `Ids.newId()`, the table has the common columns
(`created_at`, `updated_at`, `version`) and the `sparta_set_updated_at` trigger (V2 adds them; V1 is
never edited), and an edit checks the version the client last saw.

| Endpoint | Shows |
|----------|-------|
| `GET /hello` | a plain reply with `X-Request-Id` and `Cache-Control: no-store` |
| `GET /hello/pings` | a database read: `503 SERVICE_UNAVAILABLE` while PostgreSQL is down (AC-2) |
| `POST /hello/pings` `{"note": "..."}` | a strict REST body: unknown fields give `400 FIELD_INVALID`; the reply has `version` 0 and the database's `createdAt` |
| `GET /hello/pings/{id}` | one ping; `404 NOT_FOUND` if there is none |
| `PUT /hello/pings/{id}` `{"note": "...", "version": 0}` | an edit from the version the client last saw: `version` + 1, or `409 EDIT_CONFLICT` if someone saved first |
| `GET /hello/fail` | a bug: `500 INTERNAL_ERROR` and an ERROR log with the stack trace (AC-4) |
| `GET /hello/slow?ms=3000` | a slow request that still finishes during a graceful shutdown (AC-8), capped at the shutdown grace time |

It also has the sample scheduled job of PLT-07, `hello.purge-test` (`HelloJobs`): a daily purge of
`hello_ping` rows older than `sparta.hello.ping-retention-days` (30), in batches, on one pod at a time.
V3 adds the index on `created_at` it needs.

| Management endpoint (port 8081) | Shows |
|----------|-------|
| `GET /actuator/jobs` | `hello.purge-test` with its cron, last success and failure, and the pod running it now |
| `POST /actuator/jobs/hello.purge-test/run` | runs the purge now: `202`, or `409 JOB_RUNNING` if a pod already runs it |

## Its specs

- `sparta-spec/backend/00-platform/PLT-01-service-template.yml`
- `sparta-spec/backend/00-platform/PLT-03-common-columns-ids-errors.yml` (the `hello_ping` columns and the edit)
- `sparta-spec/backend/00-platform/PLT-07-jobs-leader-lock-purge.yml` (the sample purge `hello.purge-test`)

## How to run it locally

```bash
# PostgreSQL (until PLT-02 brings docker compose):
docker run -d --name hello-pg -e POSTGRES_USER=hello_app -e POSTGRES_PASSWORD=pw -e POSTGRES_DB=hello -p 5432:5432 postgres:17-alpine

# Migrations, as the Flyway Job does it (then the process exits):
SPARTA_MIGRATE_ONLY=true SPRING_DATASOURCE_PASSWORD=pw ./gradlew :services:hello:bootRun

# The service:
SPRING_DATASOURCE_PASSWORD=pw ./gradlew :services:hello:bootRun
curl localhost:8080/hello
curl localhost:8081/actuator/health/readiness
```

Tests: `./gradlew :services:hello:test` (needs Docker for Testcontainers).

Image (tagged with the commit id, never `latest`):

```bash
docker build -f deploy/docker/Dockerfile.service --build-arg SERVICE=hello \
  --build-arg GIT_COMMIT=$(git rev-parse HEAD) -t sparta/hello:$(git rev-parse HEAD) .
```

On kind (cluster and PostgreSQL come with PLT-02):

```bash
helm dependency build services/hello/chart
helm upgrade --install hello services/hello/chart --set image.digest=<sha256:...> \
  --set-string secretValues.SPRING_DATASOURCE_PASSWORD=... \
  --set-string secretValues.MIGRATION_DB_USERNAME=... --set-string secretValues.MIGRATION_DB_PASSWORD=...
kubectl get pods -o wide        # 2 pods, on 2 nodes
# hello has no route through the gateway (it is in no contract), so reach it directly:
kubectl -n sparta port-forward svc/hello 18080:http &  curl localhost:18080/hello
```

## Settings it reads

The shared `sparta.service.*` settings of `contracts/config/config-catalogue.yaml`
(ports 8080 / 9090 / 8081, shutdown grace 20 s, pre-stop sleep 5 s, body limit 1 MB,
pool size 10, connect timeout 2 s, statement timeout 5 s), the job settings `sparta.jobs.*` and
`sparta.purge.*` (see `libs/platform-jobs/README.md`), and its own `sparta.hello.ping-retention-days` (30).
Each one can be overridden with its environment variable, for example `SPARTA_SERVICE_DB_POOL_SIZE=4`
or `SPARTA_HELLO_PING_RETENTION_DAYS=7`.

| Variable | Kind | Default |
|----------|------|---------|
| `SPRING_DATASOURCE_URL` | setting | `jdbc:postgresql://localhost:5432/hello` |
| `SPRING_DATASOURCE_USERNAME` | setting | `hello_app` |
| `SPRING_DATASOURCE_PASSWORD` | secret | none: start-up stops when it is missing |

## Contracts it serves and calls

- Serves: `grpc.health.v1` Health/Check on port 9090 (SERVING when ready); the REST endpoints
  above, whose generated OpenAPI is at `:8081/v3/api-docs`. Errors use the `Error` schema of
  `contracts/openapi/common.yaml` with codes from `contracts/errors/error-catalogue.yaml`.
- Calls: nothing.

## Owner

Platform (PLT specs).
