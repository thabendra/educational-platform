# chat

The Chat service: friends' private chats, group rooms about videos, and doubts that vendors answer with the Channel
badge (§5.10, §5.12, §8.10). It owns those tables and keeps read-only copies of what other services own: people from
Account (`user_copy`) and the AVAILABLE and DELETED videos from Video (`video_copy`), both from CHT-01. Made from the
PLT-01 template (`deploy/scripts/new-service.sh chat`). It has no API yet (CHT-02 brings the first), so its smoke
tests use the management port (`smoke/smoke.sh`).

## What the service does

It carries chat messages, rooms and doubts in real time. Until CHT-02 it serves only the platform's endpoints.

## Its specs

- `sparta-spec/backend/07-chat/CHT-01-copy-listeners.yml`: the service from the template (step 1, decision D202 a:
  its own `chat` database, no Redis yet; the sockets' spec turns it on, local port 6382 in deploy/local); the copies
  come in step 2.
- CHT-02 to CHT-18: later.

## How to run it locally

```bash
# PostgreSQL first (docker compose comes with PLT-02), then, from the repository root:
SPRING_DATASOURCE_PASSWORD=<local password> ./gradlew :services:chat:bootRun
curl localhost:8081/actuator/health/readiness
```

Tests: `./gradlew :services:chat:check` (needs Docker for Testcontainers): tests, coverage ≥ 70 %, the migration
upgrade test and locked versions (see `libs/platform-starter/README.md`, Build gates).

Image: `docker build -f deploy/docker/Dockerfile.service --build-arg SERVICE=chat --build-arg GIT_COMMIT=$(git rev-parse HEAD) -t sparta/chat:$(git rev-parse HEAD) .`

On kind:
`helm dependency build services/chat/chart && helm upgrade --install chat services/chat/chart --set image.digest=<digest> --set-string secretValues.SPRING_DATASOURCE_PASSWORD=... --set-string secretValues.MIGRATION_DB_USERNAME=... --set-string secretValues.MIGRATION_DB_PASSWORD=...`

## Settings it reads

Every service reads the shared `sparta.service.*` settings (ports, timeouts, pool size) from
`contracts/config/config-catalogue.yaml`. Its own settings live under `sparta.chat.*` in the
same catalogue and are read with `@ConfigurationProperties("sparta.chat")`.

| Setting | Environment variable | Default | Used for |
|---------|----------------------|---------|----------|
| —       | —                    | —       | —        |

Secrets (environment variables from the Kubernetes Secret, never in files): `SPRING_DATASOURCE_PASSWORD`.

## Contracts it serves and calls

- Serves: `grpc.health.v1` Health/Check; add the REST, gRPC and event contracts from `contracts/`.
- Calls: none yet.

## Owner

Chat (CHT specs).
