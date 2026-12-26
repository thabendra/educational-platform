# Local environment (PLT-02)

The whole of SPARTA on your computer, with no AWS account and no cost (CR-01). CI runs the same scripts.

```
kind cluster "sparta"                    next to it, on Docker network "kind"
├── control plane  ← localhost:8080      ├── sparta-postgres     5 databases (+ hello), 2 users each
├── worker 1       zone-a                ├── sparta-redis-<svc>  6 Redis
└── worker 2       zone-b                ├── sparta-localstack   S3, SES, KMS, SQS, SNS (fake AWS)
                                         └── sparta-registry     images, pulled by digest
```

## Commands

All from the repository root, in bash (Git Bash on Windows).

| Command | What it does |
|---|---|
| `deploy/local/scripts/up.sh` | Starts everything. Safe to run again: steps that are done say `SKIPPED`. The cluster tools come from `deploy/platform/install.sh local` (PLT-11). |
| `deploy/local/scripts/up.sh --with linkerd` | Also installs the Linkerd mesh (mutual TLS between pods; its trust anchor is kept in `.secrets.env`). |
| `deploy/local/scripts/up.sh --with observability` | Also installs Prometheus, Loki, Tempo, Grafana and Mailpit. |
| `deploy/local/scripts/check-observability.sh` | Checks traces, logs, masking and a stopped collector end to end (PLT-08); needs `--with observability` and hello. |
| `deploy/local/scripts/deploy.sh <service>` | Builds the image, pushes it to `localhost:5001`, installs the chart by digest; the Flyway Job runs first. Extra Helm arguments go after the name, e.g. `deploy.sh hello --set replicas=2`. |
| `deploy/local/scripts/status.sh` | Containers, nodes with their zones, pods. |
| `deploy/local/scripts/down.sh` | Stops for the day. Data and cluster are kept; `up.sh` is back in about a minute. |
| `deploy/local/scripts/reset.sh` | Deletes the cluster, containers and data (asks first; `--yes` in CI). Keeps `.secrets.env` unless `--secrets`. |

First run:

```bash
deploy/local/scripts/up.sh
deploy/local/scripts/deploy.sh hello
curl -i http://localhost:8080/hello
```

## Ports

All on `127.0.0.1` only.

| Port | What | Inside the cluster |
|---|---|---|
| 8080 | ingress-nginx: the gateway, the cluster's one Ingress (GW-01) | |
| 4566 | LocalStack | `http://sparta-localstack:4566` |
| 5433 | PostgreSQL (not 5432, so it never clashes with a PostgreSQL installed on the computer) | `sparta-postgres:5432` |
| 6379 – 6384 | Redis: account, gateway, video, chat, notification, web | `sparta-redis-<svc>:6379` |
| 5001 | image registry | pods pull `localhost:5001/<svc>@sha256:…` |
| 3000 | Grafana (`--with observability`), via `kubectl --context kind-sparta -n platform port-forward svc/grafana 3000:80` | |
| 8025, 1025 | Mailpit web and SMTP (`--with observability`) | |

`up.sh` stops and names the program if one of these ports is already taken.

## Memory

About 2 GB for the data stores, 10–12 GB with every service and `--with observability` (§9.3).
`up.sh` stops below 6 GB of Docker memory and warns below 10 GB; then deploy services one by one
as a flow needs them.

On Windows the memory is set for WSL 2 in `%USERPROFILE%\.wslconfig`:

```ini
[wsl2]
memory=12GB
```

then run `wsl --shutdown` and start Docker Desktop again.

## Tools

Versions are pinned in [`versions.env`](versions.env). CI installs exactly these; on a laptop,
`up.sh` accepts these or newer releases of the same major version, and stops before changing
anything if a tool is missing or older.

| Tool | Windows | macOS | Linux |
|---|---|---|---|
| Docker | Docker Desktop | Docker Desktop | Docker Engine + compose plugin |
| kind | `winget install Kubernetes.kind` | `brew install kind` | release binary |
| kubectl | `winget install Kubernetes.kubectl` | `brew install kubectl` | release binary |
| Helm | `winget install Helm.Helm` | `brew install helm` | release binary |
| Terraform | `winget install Hashicorp.Terraform` | `brew install hashicorp/tap/terraform` | release binary |
| tflocal | `pip install terraform-local==<TFLOCAL_VERSION>` | same | same |
| bash | Git Bash | built in | built in |

**Windows notes**

- Docker Desktop ships its own, older `kubectl`, and its folder comes first on `PATH`. If `up.sh`
  says kubectl is too old, put the new one first for Git Bash, e.g. copy it to `~/bin` (`%USERPROFILE%\bin`).
- Turn off **Settings → Resources → Advanced → Resource Saver** in Docker Desktop. It pauses the
  engine when Docker is idle, and older versions do not always wake up again ("no route to host").
- tflocal is a Python script; on Windows the scripts run it through `python`.

## Passwords and secrets

`up.sh` writes random passwords to `deploy/local/.secrets.env` on the first run and never
overwrites them. Git ignores the file. They go into PostgreSQL, Redis and the Kubernetes Secrets
`<svc>-db` (`app-username`, `app-password`, `migrator-username`, `migrator-password`) and
`<svc>-redis` (`password`) in namespace `sparta`. No password is in any committed file.

If LocalStack asks for a token, create a free account at https://app.localstack.cloud and add
`LOCALSTACK_AUTH_TOKEN=<token>` to `deploy/local/.secrets.env`.

## Databases

One database per service; each has two users (§8.14), made by
[`deploy/sql/bootstrap-databases.sql`](../sql/bootstrap-databases.sql) (shared with PLT-11):

- `<svc>_migrator` owns the schema and runs Flyway (only the migration Job uses it);
- `<svc>_app` reads and writes rows only: no `CREATE`, no `TRUNCATE`, no other database.

A new table needs no extra grant. `up.sh` runs the bootstrap on every start, so a new service's
database appears by adding it to `DATABASES` in `scripts/lib.sh` and `SPARTA_DATABASES` in `compose.yaml`.

## Never real AWS

The scripts set the fake key `test/test` and the endpoint `http://localhost:4566`, and stop at once
if `AWS_PROFILE` or a real key or endpoint is set.

## When something is wrong

- `deploy/local/scripts/status.sh` shows what is not healthy.
- LocalStack keeps no data: after it restarts, `up.sh` creates the buckets again; uploaded test files are gone.
- `docker info` fails although Docker Desktop says "Engine running": quit Docker Desktop, run
  `wsl --shutdown`, start it again.
- Start over: `deploy/local/scripts/reset.sh`, then `up.sh`.
- A service's migration Job fails with "Found non-empty schema(s)": a table was created in its database
  by hand. Drop it (or `reset.sh`); only Flyway creates tables.
