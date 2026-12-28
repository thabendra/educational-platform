# account

## What the service does

Owns the accounts: sign-up, login, sessions, password reset and invites. It is the only service that can create
access tokens: it signs them with its private key and publishes the public keys (JWKS), so the gateway and Chat
check tokens without calling it (§8.5).

## Its specs

- `sparta-spec/backend/03-account/` — ACC-01 (signing keys and JWKS) to ACC-10; built so far: ACC-01, ACC-02
  (sessions and refresh), ACC-03 (start sign-up), ACC-05 (resend the code).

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
of the code emails: without it Account does not start. Sessions (ACC-02) read `sparta.account.session.*`:
`idle-ttl-sec` (30 min), `remember-me-ttl-sec` (30 days) and `refresh-repeat-sec` (30 s, the one repeat of a lost
reply), and `token.access-ttl-sec` (60 s) for the access tokens.

Secrets (environment variables from the Kubernetes Secret, never in files): `SPRING_DATASOURCE_PASSWORD`,
`SPRING_DATA_REDIS_PASSWORD`.

## Contracts it serves and calls

- Serves: `grpc.health.v1` Health/Check; `GET /.well-known/jwks.json` (ACC-01); `POST /v1/signups` (ACC-03,
  `contracts/openapi/account-api.yaml#startSignup`); `POST /v1/auth/refresh` (ACC-02, `#refresh`);
  `POST /v1/signups/{signupId}/resend` (ACC-05, `#resendSignupCode`).
- Uses: its PostgreSQL (`users`), its own Redis (pending sign-ups, codes, username holds and sessions: the Lua
  scripts in `src/main/resources/redis/`) and SES (the code email; LocalStack on kind).

## Sessions and refresh (ACC-02)

```
POST /v1/auth/refresh {refreshToken: T1, active}
  rotate_refresh (one Lua call):  T1 working          → T2 is the session's one working token, T1 kept as used
                                  T1 used ≤ 30 s ago, its replacement unused, not repeated → once more (CR-17)
                                  T1 used otherwise   → reuse: every session of the user ends, 401
                                  no session          → 401 SESSION_EXPIRED
  then the user's status and role from PostgreSQL (500 ms): SUSPENDED → 403, REMOVED → 401, else the current role
```

- Redis keys: `session:{sid}` (hash), `rt:{hash}` → sid, `rt_used:{hash}` (reuse and the one repeat),
  `user_sessions:{userId}`. Only SHA-256 hashes of refresh tokens are stored; tokens and hashes are never logged.
- A session's life is its key's TTL: an active refresh (or any refresh of a Remember me session) sets it again.
- `SessionService` (create, refresh, endOne, endAll, endAllExcept) is what login, logout, password changes and
  suspensions use.
- Metrics: `account_refresh_total{result=ok|repeated|expired|reused|suspended}`; `account_sessions_active`, every
  pod's SCAN count of `session:*` each 60 s (take the max). Logs: `session.created` INFO, `session.reuse` WARN.
- Calls: no other service.

## Resend the sign-up code (ACC-05)

```
POST /v1/signups/{signupId}/resend   (no body, no Idempotency-Key: the 60 s cooldown limits it)
  not a UUID / no sign-up → 404 SIGNUP_NOT_FOUND     replaced by a newer one → 410 SIGNUP_REPLACED
  username in users → 409 USERNAME_TAKEN
  resend_code (one Lua call): the hold held by another sign-up → 409; cooldown → 429 RESEND_TOO_SOON;
     5 codes this hour (shared with password reset) → 429 CODE_LIMIT (retryAfterSec);
     5 resends used → 429 CODE_LIMIT (no wait: only a new sign-up helps);
     else the new code (only it works, 10 min, 5 tries) and the username hold renewed for 10 min
  the email; SES down → undo_resend gives back the cooldown and the counts → 503 EMAIL_UNAVAILABLE
  202 CodeSent {…, resendsLeft}
```

- Metric `account_signup_resend_total{result=ok|not_found|replaced|username_taken|too_soon|limited|email_down}`;
  log `signup.code_resent` INFO (signupId, emailDomain; never the email or the code).

## Owner

Account (ACC specs).
