# libs/platform-starter

What every SPARTA Java service gets by adding one dependency (PLT-01):

```kotlin
dependencies { implementation(project(":libs:platform-starter")) }
```

| Part | What it does |
|------|--------------|
| Settings | Defaults for every `sparta.*` setting from `contracts/config/config-catalogue.yaml`; environment variables override them. A missing `${SECRET}` in `application.yml` stops start-up naming it. |
| Ports | HTTP `sparta.service.http-port`, gRPC `…grpc-port` (own Netty server), management `…management-port`. |
| Request id | `X-Request-Id` kept when it is a valid UUID, else a new UUIDv7; in the log context, the trace and every reply, with `Cache-Control: no-store`. gRPC reads metadata `x-request-id`. |
| Errors | Every error is the `Error` schema of `contracts/openapi/common.yaml` with a catalogue code and message; no stack traces reach the client. A `SpartaException` keeps its code, field and details (PLT-03); a lost version check gives 409 `EDIT_CONFLICT`; an unhandled constraint gives 500 with its name in the log only; a down database or Redis gives 503 `SERVICE_UNAVAILABLE`. gRPC methods send the same codes (`google.rpc.ErrorInfo`). Counted in `sparta_errors_total`. A feature's own `@RestControllerAdvice` or `GrpcExceptionHandler` takes precedence. See `libs/platform-core/README.md`. |
| Body limit | Over `sparta.service.max-request-bytes` gives 413 before the body is read. |
| JSON | `lenientMapper` (default, ignores unknown fields) for events and everything else; `restRequestMapper` (refuses unknown fields) only for REST bodies. Times in UTC with exactly three digits of milliseconds and `Z` (`2026-11-22T10:15:30.123Z`); the JVM and Hibernate run in UTC too. |
| Health | `/actuator/health/liveness` and `/readiness` on the management port, never checking PostgreSQL, Redis or other services. gRPC Health follows readiness. Readiness turns DOWN at shutdown. |
| Management | Only `/actuator/health/**`, `/actuator/info` (name, version, commit id), `/v3/api-docs` and, in services with `libs/platform-jobs`, `/actuator/jobs` (PLT-07), on the management port. |
| Database | JPA only maps (`ddl-auto=validate`, `open-in-view=false`, batch fetch 50); Flyway off in the app. Flyway reads `db/common`, then `db/outbox` when the service has `libs/platform-outbox` (PLT-04), `db/listener` when it has `libs/platform-listener` (PLT-05), `db/jobs` when it has `libs/platform-jobs`, then `db/migration`. Pool size, connect timeout and `statement_timeout` from the catalogue. |
| Migrate-only | `SPARTA_MIGRATE_ONLY=true`: no servers, Flyway runs, the process exits. Used by the chart's Flyway Job. |
| Shutdown | Graceful: running requests finish within `sparta.service.shutdown-grace-sec`. |
| Logs | One JSON object per line: time, level, service, requestId, traceId, message, then the event's fields. |

Shared test helper (test fixtures): `com.sparta.platform.testing.ErrorSchema.assertValid(json)` checks a
reply against the `Error` schema. Use it with `testImplementation(testFixtures(project(":libs:platform-starter")))`.
