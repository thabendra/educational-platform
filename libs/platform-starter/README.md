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
| Management | Only `/actuator/health/**`, `/actuator/info` (name, version, commit id), `/v3/api-docs` and, in services with `libs/platform-jobs`, `/actuator/jobs` (PLT-07), in services with `libs/platform-copy`, `POST /actuator/resync/{table}` (PLT-06), on the management port. |
| Database | JPA only maps (`ddl-auto=validate`, `open-in-view=false`, batch fetch 50); Flyway off in the app. Flyway reads `db/common`, then `db/outbox` when the service has `libs/platform-outbox` (PLT-04), `db/listener` when it has `libs/platform-listener` (PLT-05), `db/copy` when it has `libs/platform-copy` (PLT-06), `db/jobs` when it has `libs/platform-jobs`, then `db/migration`. Pool size, connect timeout and `statement_timeout` from the catalogue. |
| Migrate-only | `SPARTA_MIGRATE_ONLY=true`: no servers, Flyway runs, the process exits. Used by the chart's Flyway Job. |
| Shutdown | Graceful: running requests finish within `sparta.service.shutdown-grace-sec`. |
| Logs | One JSON object per line on stdout, secret fields masked; the OpenTelemetry agent sends the same records to the collector (PLT-08). See **Logging rules** below. |

## Logging rules (PLT-08)

Every service logs the same way, so one request can be followed across all services and no log ever holds a secret
or personal data (NFR-MA-01, NFR-SE-10, NFR-PR-07).

### Format

One JSON object per line on stdout (`SpartaJsonLogFormatter`), and the same record over OTLP to the collector
(the agent's logback appender), with the log context and the key-value pairs as attributes:

| Field | What |
|-------|------|
| `@timestamp` | UTC, milliseconds |
| `level`, `service`, `logger`, `message` | |
| `request_id`, `trace_id`, `span_id` | from the log context: the request-id filter, gRPC interceptor or listener sets `request_id`; the agent sets `trace_id` and `span_id` |
| `user_id`, `event_id` | when known (`event_id` while a listener handles an event) |
| `event` and the event's own fields | as the spec lists them under `observability.logs`, e.g. `event=signup.started` |
| `error.stack` | the stack trace, on the one ERROR line of an exception |

Rules:

- `message` is a short fixed sentence; the variable parts are **fields**, never glued into the text:
  `log.atInfo().addKeyValue("event", "signup.started").addKeyValue("userId", id).log("signup.started")`.
- At INFO only the events and fields each spec lists under `observability.logs`; nothing else.
- Levels: **ERROR** a person must look; **WARN** a handled problem worth counting; **INFO** one line per important
  business step; **DEBUG** off on AWS.
- An exception is logged once, at ERROR, with its stack trace. Never log and re-throw the same exception.
- Log user ids, never passwords, codes, tokens, cookies, email addresses, names, chat or doubt text, or request and
  response bodies. Choose each field on purpose; never log a whole object or body.
- An error code is the field `errorCode` (never `code`). One-time codes are never put in any field.
- An email address may be logged as `emailDomain` only.

### Masking: two layers

1. **In the service** (`LogMasking`): a field named `password`, `passwordConfirm`, `currentPassword`, `newPassword`,
   `newPasswordConfirm`, `otp`, `verificationCode`, `resetCode`, `inviteCode`, `token`, `accessToken`,
   `refreshToken`, `resetToken`, `uploadToken`, `authorization`, `cookie`, `x-upload-token`, `email`, `firstName`,
   `lastName`, `body` or `text`, in any case, is written as `***`.
2. **In the collector** (`transform/mask` in `deploy/helm/otel-collector/values.yaml`): the same keys in any case
   become `***` in the OTLP records, and text that looks like a JWT, a bearer token or an email address becomes
   `[REDACTED]` in log bodies and in log and span attributes. Layer 2 does not apply to stdout (`kubectl logs`).

`CollectorMaskingConfigTest` keeps the two key lists equal: add a key to both, or the build fails. The masking is a
safety net; the rules above are what keep secrets out.

### What the agent never records

HTTP headers, request bodies, and SQL parameter values (SQL shows `?`). Spans for `/actuator/**` are dropped by the
collector. The agent's own AWS SDK messaging propagation is off, so a message carries exactly one `traceparent`
(the outbox's); note that the AWS SDK instrumentation still sends `X-Amzn-Trace-Id`, which SQS keeps as the system
attribute `AWSTraceHeader`. Agent settings: `deploy/docker/otel-agent.properties` (the same everywhere) and the chart's
`_otel-env.tpl` (per environment).

## Test helpers (test fixtures)

Use them with `testImplementation(testFixtures(project(":libs:platform-starter")))`.

- `ErrorSchema.assertValid(json)` checks a reply against the `Error` schema.
- `OtelCollector` (PLT-08): a collector in Testcontainers with the processors of the real `values.yaml`, writing to
  files the test reads back (`spans()`, `logs()`, `metrics()`, `await(...)`). For tests tagged `@Tag("agent")`, which
  the `sparta.agent-test` Gradle plugin runs in `agentTest` with the OpenTelemetry agent attached:
  `./gradlew :services:hello:agentTest`. Examples: `ObservabilityAgentTest` (hello), `OutboxAgentTest`.
- `@ApiTest("<operation>")` and `@AccessTest(value = "<operation>", role = "<ROLE>" | AccessTest.NO_TOKEN)` (PLT-09):
  mark the test of a contract operation. Ids are the specs' own strings: `startSignup`, `Mutation.startUpload`,
  `VideoService/GetWatchVideo`, `account.created`, `messageSend`. See "API and access-test coverage" below.
- `MigrationUpgrade.check(url, user, password)` (PLT-09): on an empty PostgreSQL, main's migrations first, then this
  branch's, as a real deploy does. Every service has a `MigrationUpgradeTest`; Gradle extracts main's migrations from
  `origin/main` before the tests (task `extractMainMigrations`). Without `origin/main` the test is skipped locally; CI
  passes `-Psparta.upgrade.required=true`, which makes that a failure.

## Build gates (PLT-09)

Part of every module's `check`, from the build-logic conventions:

- **Coverage**: at least 70 % of the lines of business logic (`jacocoTestCoverageVerification`). Not counted:
  `*Application`, `*Configuration`, `*Properties`, `config/` and `dto/` packages, generated code. Report:
  `build/reports/jacoco/test/html/index.html`.
- **Locked dependency versions**: `gradle.lockfile` in each module. After changing a version:
  `./gradlew resolveAndLockAll --write-locks`, and commit the changed lockfiles.
- **Migration upgrade**: `MigrationUpgradeTest` (above).
- **API and access-test coverage** (`testCoverage`, `deploy/ci/test-coverage.py`, needs Python 3 with PyYAML): every
  operation listed by the service's specs in `status/specs-done.txt` (`api.external`, `api.grpc_serves`,
  `api.realtime`, `messaging.produces/consumes`) has an `@ApiTest`. A GraphQL field with `@auth(roles: [...])` also
  needs an `@AccessTest` for every allowed role, one for a role that isn't allowed and one with `NO_TOKEN`; a REST
  operation with a security requirement one with a role and one with `NO_TOKEN` (its roles aren't in the contract).
  A spec that names an operation its contract doesn't have fails too. Check a spec before it is done:
  `python3 deploy/ci/test-coverage.py <service> --all-specs`.

In CI only (pull requests and main), after `check`:

- **SonarQube** (`deploy/ci/sonar-gate.sh`): a temporary SonarQube Community server in the job scans the service
  (`sparta-<service>`) or all libraries (`sparta-libs`). It fails on any open BLOCKER or HIGH issue, any security issue
  of MEDIUM or higher (Community rates string-built SQL, `java:S2077`, MEDIUM) and any HIGH-probability security
  hotspot; the list is in the job summary. Rules: `deploy/ci/sonar-report.py`. Locally (optional, the server takes
  several minutes to start the first time): `deploy/ci/sonar-gate.sh scan :services:hello:sonar sparta-hello`, then
  `deploy/ci/sonar-gate.sh stop`. Each scan needs a fresh server (it sets a one-time random admin password).
- **Secrets** (`deploy/ci/security-scan.sh secrets <range>`, gitleaks): the commits of each pull request or push
  (job `secrets` in `ci.yml`); the whole history weekly (`security-weekly.yml`). Values are redacted in the report. A
  fake credential in a test must not look like a real key.
- **Vulnerable dependencies** (`deploy/ci/security-scan.sh deps <name> <lockfile>...`, Trivy): each service's job
  `security` scans its own lockfile plus the libraries' and the settings'; the `platform` job scans the libraries.
  HIGH or CRITICAL with a fixed version fails; without a fix it is only listed (rules: `deploy/ci/trivy-report.py`).
  Fix it with a version floor (`gradle/libs.versions.toml` and the `constraints` in `sparta.java-conventions`, then
  `./gradlew resolveAndLockAll --write-locks`), or accept it in `.trivyignore` with a reason and an `exp:` date.
  Locally: `deploy/ci/security-scan.sh deps hello services/hello/gradle.lockfile libs/*/gradle.lockfile`.
- **Image** (main only, job `image` in `_service.yml`, NFR-MA-06): `deploy/docker/Dockerfile.service` is built once
  per commit as `ghcr.io/<owner>/sparta-<service>:<commit id>`, scanned with Trivy before it is pushed
  (`deploy/ci/security-scan.sh image <service> <image>`, same rules as the lockfiles), pushed, and from then on used
  by its digest only (in the job summary and the job's `digest` output). A rerun finds the tag and reuses its digest.
  It carries a build-provenance and an SBOM (SPDX, Syft) attestation; check one with
  `gh attestation verify oci://ghcr.io/<owner>/sparta-<service>@<digest> --owner <owner>`. Locally, on a slow line
  (the jar scan needs Trivy's 1 GB Java database): `TRIVY_IMAGE_ARGS="--pkg-types os"`.
- **Chart** (`deploy/ci/chart-check.sh services/<service>/chart`): each service's job `chart` runs `helm lint
  --strict` and `helm template` with the local values and in aws mode, then checks the manifests with kubeconform
  against the kind cluster's Kubernetes version (a misspelled field fails here, not at deploy time).
- **Contracts** (`deploy/ci/contract-checks.sh origin/main`, `contracts.yml`), when `contracts/**` changes: nothing may
  break a caller compared with main: buf (proto), oasdiff (OpenAPI), graphql-inspector (GraphQL),
  `asyncapi-breaking.py` (events, WebSocket, SSE), `error-catalogue-breaking.py`. There is no override: a breaking
  change is a new version instead (a `.v2` message or package, a new field next to the deprecated one).
- **Infrastructure and workflows** (`infra.yml`), when charts, `deploy/terraform/**` or `.github/**` change:
  every service chart (so a change of the library chart is checked on all of them), `deploy/ci/terraform-check.sh`
  (`fmt -check`, `validate`), actionlint, and `deploy/ci/actions-pinned.py`: every third-party action is pinned to
  a full commit with its version as a comment (`uses: owner/repo@<40 hex> # v1.2.3`).
- **Dependabot** (`.github/dependabot.yml`): one pull request a week for the actions and one for the Gradle versions
  (a major version comes alone). Its lockfile changes are checked like any other; if one is missing, run
  `./gradlew resolveAndLockAll --write-locks` on its branch. The tool images inside `deploy/ci/*.sh` are updated by
  hand.

## Log inspection

`./gradlew test agentTest logInspection` fails when any test's output holds a JWT, a bearer token, an email address or a
known test secret. Secrets, allowed text and tests that log secrets on purpose: `deploy/ci/log-inspection.txt`.

## Seeing it locally

`deploy/local/scripts/up.sh --with observability`, deploy a service, then
`kubectl --context kind-sparta -n platform port-forward svc/grafana 3000:80` and open http://localhost:3000:
Explore → Tempo → `{ span.sparta.request_id = "<X-Request-Id>" }`; a Loki line's `trace_id` opens its trace.
`deploy/local/scripts/check-observability.sh` checks it all end to end.
