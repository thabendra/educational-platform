# account

## What the service does

Owns the accounts: sign-up, login, sessions, password reset and invites. It is the only service that can create
access tokens: it signs them with its private key and publishes the public keys (JWKS), so the gateway and Chat
check tokens without calling it (§8.5).

## Its specs

- `sparta-spec/backend/03-account/` — ACC-01 (signing keys and JWKS) to ACC-10.

## How to run it locally

```bash
# PostgreSQL first (docker compose comes with PLT-02), then, from the repository root:
SPRING_DATASOURCE_PASSWORD=<local password> ./gradlew :services:account:bootRun
curl localhost:8081/actuator/health/readiness
```

Tests: `./gradlew :services:account:check` (needs Docker for Testcontainers): tests, coverage ≥ 70 %, the migration
upgrade test and locked versions (see `libs/platform-starter/README.md`, Build gates).

Image: `docker build -f deploy/docker/Dockerfile.service --build-arg SERVICE=account --build-arg GIT_COMMIT=$(git rev-parse HEAD) -t sparta/account:$(git rev-parse HEAD) .`

On kind:
`helm dependency build services/account/chart && helm upgrade --install account services/account/chart --set image.digest=<digest> --set-string secretValues.SPRING_DATASOURCE_PASSWORD=... --set-string secretValues.MIGRATION_DB_USERNAME=... --set-string secretValues.MIGRATION_DB_PASSWORD=...`

## Settings it reads

Every service reads the shared `sparta.service.*` settings (ports, timeouts, pool size) from
`contracts/config/config-catalogue.yaml`. Its own settings live under `sparta.account.*` in the
same catalogue and are read with `@ConfigurationProperties("sparta.account")`.

The catalogue names each one and its environment variable. Sign-up (ACC-03) reads `sparta.account.password.*`
(lengths, Argon2id cost), `name.max-length`, `username.pattern`, `code.*` (length, life, cooldown, per hour,
resends) and `signup.*` (pending life, username hold). It also needs `SPARTA_EMAIL_FROM`, the verified SES sender
of the code emails: without it Account does not start.

Secrets (environment variables from the Kubernetes Secret, never in files): `SPRING_DATASOURCE_PASSWORD`,
`SPRING_DATA_REDIS_PASSWORD`.

## Contracts it serves and calls

- Serves: `grpc.health.v1` Health/Check; `GET /.well-known/jwks.json` (ACC-01); `POST /v1/signups` (ACC-03,
  `contracts/openapi/account-api.yaml#startSignup`).
- Uses: its PostgreSQL (`users`), its own Redis (pending sign-ups, codes, username holds: the Lua scripts in
  `src/main/resources/redis/`) and SES (the code email; LocalStack on kind).
- Calls: no other service.

## Owner

Account (ACC specs).
