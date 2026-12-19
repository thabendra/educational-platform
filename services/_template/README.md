# _template

The copy-me starting point for every SPARTA Java service (PLT-01). Make a new service with:

```bash
deploy/scripts/new-service.sh <name>      # e.g. billing  ->  services/billing/
```

The script puts the name everywhere it appears: the folder, the Java package and class,
`application.yml`, the chart and this README. The new folder joins the root Gradle build on its own.
Then replace the sections below with the service's own facts. Keep the headings: every service
README has them (NFR-MA-12).

---

## What the service does

One or two sentences: what it owns and why it exists.

## Its specs

- `sparta-spec/backend/...` — list each spec this service implements.

## How to run it locally

```bash
# PostgreSQL first (docker compose comes with PLT-02), then, from the repository root:
SPRING_DATASOURCE_PASSWORD=<local password> ./gradlew :services:_template:bootRun
curl localhost:8081/actuator/health/readiness
```

Tests: `./gradlew :services:_template:check` (needs Docker for Testcontainers): tests, coverage ≥ 70 %, the migration
upgrade test and locked versions (see `libs/platform-starter/README.md`, Build gates).

Image: `docker build -f deploy/docker/Dockerfile.service --build-arg SERVICE=_template --build-arg GIT_COMMIT=$(git rev-parse HEAD) -t sparta/template:$(git rev-parse HEAD) .`

On kind:
`helm dependency build services/_template/chart && helm upgrade --install template services/_template/chart --set image.digest=<digest> --set-string secretValues.SPRING_DATASOURCE_PASSWORD=... --set-string secretValues.MIGRATION_DB_USERNAME=... --set-string secretValues.MIGRATION_DB_PASSWORD=...`

## Settings it reads

Every service reads the shared `sparta.service.*` settings (ports, timeouts, pool size) from
`contracts/config/config-catalogue.yaml`. Its own settings live under `sparta.template.*` in the
same catalogue and are read with `@ConfigurationProperties("sparta.template")`.

| Setting | Environment variable | Default | Used for |
|---------|----------------------|---------|----------|
| —       | —                    | —       | —        |

Secrets (environment variables from the Kubernetes Secret, never in files): `SPRING_DATASOURCE_PASSWORD`.

## Contracts it serves and calls

- Serves: `grpc.health.v1` Health/Check; add the REST, gRPC and event contracts from `contracts/`.
- Calls: none yet.

## Owner

The team or person who answers for this service.
