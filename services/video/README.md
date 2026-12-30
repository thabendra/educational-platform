# video

The Video service: vendors' videos, from the upload to the published stream, and what customers watch (§5, §8.7,
§8.8). It owns the video tables and keeps read-only copies of what other services own: the vendors' channel names,
status and content rights from Account (`vendor_copy`, VID-01) and the subscriber counts from Engagement (VID-19).
Made from the PLT-01 template (`deploy/scripts/new-service.sh video`).

## Its specs

- `sparta-spec/backend/04-video/VID-01-vendor-copy-listener.yml`: step 1 so far, the service from the template
  (no database table yet, no API); the vendor copy comes next.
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
migration user; the pods use `video_app`), no Redis yet, priority `sparta-standard`, and the default autoscaler
(2 to 4 pods at 70 % CPU; one pod locally).

Smoke tests (`smoke/smoke.sh`, run by `deploy/ci/service-smoke.sh` after the deploy on kind): Video has no API yet,
so they run on the management port (`svc/video-management`, the script's `# smoke-port: management` line): live,
ready (the database answers and the migrations ran), `/actuator/info`, and no other endpoint open there.

## Settings it reads

Every service reads the shared `sparta.service.*` settings (ports, timeouts, pool size) from
`contracts/config/config-catalogue.yaml`. Video's own settings are the catalogue's `video.*` (as `sparta.video.*`);
none is read yet: each spec binds the ones it uses.

| Setting | Environment variable | Default | Used for |
|---------|----------------------|---------|----------|
| —       | —                    | —       | —        |

Secrets (environment variables from the Kubernetes Secret `video-db`, never in files): `SPRING_DATASOURCE_USERNAME`,
`SPRING_DATASOURCE_PASSWORD`.

## Contracts it serves and calls

- Serves: `grpc.health.v1` Health/Check. The video REST, GraphQL and gRPC contracts come with VID-02 onwards.
- Calls: none yet. VID-01's vendor copy will read `account.*` events from `sparta-video--account-events` and call
  Account's `AccountSyncService/ListAccountsForSync` for its resync.

## Owner

Video (VID specs).
