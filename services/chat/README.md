# chat

The Chat service: friends' private chats, group rooms about videos, and doubts that vendors answer with the Channel
badge (§5.10, §5.12, §8.10). It owns those tables and keeps read-only copies of what other services own: people from
Account (`user_copy`) and the AVAILABLE and DELETED videos from Video (`video_copy`), both from CHT-01. Made from the
PLT-01 template (`deploy/scripts/new-service.sh chat`). It has no API yet (CHT-02 brings the first), so its smoke
tests use the management port (`smoke/smoke.sh`).

## What the service does

It carries chat messages, rooms and doubts in real time. Until CHT-02 it serves only the platform's endpoints.

## Its specs

- `sparta-spec/backend/07-chat/CHT-01-copy-listeners.yml`: the service from the template (decision D202 a: its own
  `chat` database, no Redis yet; the sockets' spec turns it on, local port 6382 in deploy/local), and `user_copy` and
  `video_copy` with their listeners and resyncs (below).
- CHT-02 to CHT-18: later.

## The copies (CHT-01)

```
Account ── account.created/renamed/suspended/reactivated/removed ─▶ sparta-chat--account-events ─▶ user_copy
Video   ── video.published/updated/deleted ───────────────────────▶ sparta-chat--video-events ───▶ video_copy
resync (start-up if empty, weekly, POST /actuator/resync/<table>): ListAccountsForSync, ListVideosForSync
later: CreateRoom and AddVideoToRoom apply Video's GetVideoSummary to video_copy (CHT-06, CHT-07), same rule
```

| Table | Group (version column) | Written by | Version |
|---|---|---|---|
| `user_copy` | profile: role, username, first_name, last_name (`version`) | created, renamed | Account's + 1 |
| | status: ACTIVE, SUSPENDED, DELETED (`status_version`) | created, suspended, reactivated, removed | Account's + 1 |
| `video_copy` | video: vendor_id, status AVAILABLE or DELETED (`version`) | published, deleted | Video's + 1 |
| | details: title, thumb_key (`details_version`) | published, updated | Video's + 1 |
| | channel: channel_name, every row of the vendor (`channel_name_version`) | published, a vendor's rename | Account's + 1 |

- Every role is copied; an invited vendor is ACTIVE here; no vendor_name column (the channel name is per video).
- The details are their own group (D204 a): video.updated changes only them, one that comes before its publish is
  kept (the row has no status until then, so it is not Available), and a late one never undoes a delete (AC-2).
- video.published's channelNameVersion is already Account's + 1 (Video's `name_version`), taken as it is; 0 sets
  no name. account.removed reaches this queue since CHT-01 (D205 a: contract and topology).
- The thumbnail URL is built when read: the media base URL + `/` + thumb_key (§8.11). Public data only, never email.
- CHT-08 adds to suspended and removed (close the user's sockets); CHT-17 to deleted (the room's read-only week).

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
| `shared.copy.resync-weekly-cron` | `SPARTA_COPY_RESYNC_WEEKLY_CRON` | catalogue | the copies' weekly resync (PLT-06) |

Secrets (environment variables from the Kubernetes Secret, never in files): `SPRING_DATASOURCE_PASSWORD`.

## Contracts it serves and calls

- Serves: `grpc.health.v1` Health/Check; add the REST, gRPC and event contracts from `contracts/`.
- Consumes: account.created, renamed, suspended, reactivated, removed; video.published, updated, deleted (CHT-01).
- Calls: `AccountSyncService/ListAccountsForSync` and `VideoSyncService/ListVideosForSync` (the resyncs, CHT-01).

## Owner

Chat (CHT specs).
