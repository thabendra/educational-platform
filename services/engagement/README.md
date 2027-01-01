# engagement

The Engagement service: what customers do with people and videos, such as friends, likes, shares and subscriptions
(§5.13, §8.9). It owns those tables and keeps read-only copies of what other services own: people from Account
(`user_copy`) and the AVAILABLE and DELETED videos from Video (`video_copy`), both from ENG-01. Made from the PLT-01
template (`deploy/scripts/new-service.sh engagement`). It has no API yet (ENG-02 brings the first), so its smoke
tests use the management port (`smoke/smoke.sh`).

## What the service does

It answers Find people, friend requests and lists, likes, shares and subscriptions, and sends the counts that Video
and others copy (`engagement.counts`). Until ENG-02 it serves only the platform's endpoints.

## Its specs

- `sparta-spec/backend/06-engagement/ENG-01-copy-listeners.yml`: the service from the template (step 1, decision
  D198 a: its own `engagement` database, no Redis yet); the copies come in step 2.
- ENG-02 to ENG-13: later.

## How to run it locally

```bash
# PostgreSQL first (docker compose comes with PLT-02), then, from the repository root:
SPRING_DATASOURCE_PASSWORD=<local password> ./gradlew :services:engagement:bootRun
curl localhost:8081/actuator/health/readiness
```

Tests: `./gradlew :services:engagement:check` (needs Docker for Testcontainers): tests, coverage ≥ 70 %, the migration
upgrade test and locked versions (see `libs/platform-starter/README.md`, Build gates).

Image: `docker build -f deploy/docker/Dockerfile.service --build-arg SERVICE=engagement --build-arg GIT_COMMIT=$(git rev-parse HEAD) -t sparta/engagement:$(git rev-parse HEAD) .`

On kind:
`helm dependency build services/engagement/chart && helm upgrade --install engagement services/engagement/chart --set image.digest=<digest> --set-string secretValues.SPRING_DATASOURCE_PASSWORD=... --set-string secretValues.MIGRATION_DB_USERNAME=... --set-string secretValues.MIGRATION_DB_PASSWORD=...`

## Settings it reads

Every service reads the shared `sparta.service.*` settings (ports, timeouts, pool size) from
`contracts/config/config-catalogue.yaml`. Its own settings live under `sparta.engagement.*` in the
same catalogue and are read with `@ConfigurationProperties("sparta.engagement")`.

| Setting | Environment variable | Default | Used for |
|---------|----------------------|---------|----------|
| —       | —                    | —       | —        |

Secrets (environment variables from the Kubernetes Secret, never in files): `SPRING_DATASOURCE_PASSWORD`.

## Contracts it serves and calls

- Serves: `grpc.health.v1` Health/Check; add the REST, gRPC and event contracts from `contracts/`.
- Calls: none yet.

## Owner

Engagement (ENG specs).
