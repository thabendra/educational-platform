#!/usr/bin/env bash
# Shared by the local environment scripts (PLT-02). Works on Linux, macOS (bash 3.2),
# Git Bash on Windows and in CI. Sourced, never run on its own.

set -euo pipefail

# On Windows a C:/... path, which both Git Bash and Windows programs (docker, kind, helm) understand.
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && { pwd -W 2>/dev/null || pwd; })"
LOCAL_DIR="$ROOT/deploy/local"
VERSIONS_FILE="$LOCAL_DIR/versions.env"
SECRETS_FILE="$LOCAL_DIR/.secrets.env"
COMPOSE_FILE="$LOCAL_DIR/compose.yaml"
TERRAFORM_DIR="$ROOT/deploy/terraform/envs/local"
CLUSTER=sparta
CONTEXT="kind-$CLUSTER"
NODES="sparta-control-plane sparta-worker sparta-worker2"

# One database per service (compose.yaml lists the same) and one Redis per service that has one.
DATABASES="account video engagement chat notification hello"
REDIS_STORES="account gateway video chat notification web"

# Git Bash would turn /paths inside arguments into C:/... paths; docker exec needs them as they are.
export MSYS_NO_PATHCONV=1

SCRIPT_NAME="$(basename "${0%.sh}")"

say()  { printf '[%s] %s\n' "$SCRIPT_NAME" "$*"; }
fail() { printf '[%s] FAILED: %s\n' "$SCRIPT_NAME" "$*" >&2; exit 1; }

# step "<name>" <function> [args]: one line per step with OK / SKIPPED / FAILED and the time taken.
# The function returns 0 for OK, 3 for SKIPPED (nothing to do); anything else stops the script.
SKIP=3
step() {
  local name="$1"; shift
  local start=$SECONDS rc=0
  "$@" || rc=$?
  local took=$((SECONDS - start))
  case $rc in
    0) printf '[%s] %-28s OK       (%ss)\n' "$SCRIPT_NAME" "$name" "$took" ;;
    "$SKIP") printf '[%s] %-28s SKIPPED  (%ss)\n' "$SCRIPT_NAME" "$name" "$took" ;;
    *) printf '[%s] %-28s FAILED   (%ss)\n' "$SCRIPT_NAME" "$name" "$took" >&2; exit 1 ;;
  esac
}

k()     { kubectl --context "$CONTEXT" "$@"; }
# tflocal is a Python script. On Windows pip writes its first line as a Windows path, which bash
# cannot run, so it runs through Python there.
tf()    { if is_windows; then python "$(cygpath -m "$(command -v tflocal)")" "$@"; else tflocal "$@"; fi; }
h()     { helm --kube-context "$CONTEXT" "$@"; }
# Compose needs the image tags and passwords to read compose.yaml at all, even for "ps" or "stop".
dc() {
  local envs="--env-file $VERSIONS_FILE"
  [ -f "$SECRETS_FILE" ] && envs="$envs --env-file $SECRETS_FILE"
  docker compose --project-directory "$LOCAL_DIR" -f "$COMPOSE_FILE" $envs "$@"
}
upper() { echo "$1" | tr '[:lower:]-' '[:upper:]_'; }

load_versions() {
  [ -f "$VERSIONS_FILE" ] || fail "missing $VERSIONS_FILE"
  set -a; . "$VERSIONS_FILE"; set +a
}

load_secrets() {
  [ -f "$SECRETS_FILE" ] || fail "missing $SECRETS_FILE; run deploy/local/scripts/up.sh first"
  set -a; . "$SECRETS_FILE"; set +a
}

# CR-01 / NFR-CAP-08: never a real AWS account. Stops before anything else is done (AC-10).
guard_aws() {
  if [ -n "${AWS_PROFILE:-}" ] || [ -n "${AWS_DEFAULT_PROFILE:-}" ]; then
    fail "real AWS credentials are not allowed (AWS_PROFILE=${AWS_PROFILE:-${AWS_DEFAULT_PROFILE:-}} is set). Run 'unset AWS_PROFILE AWS_DEFAULT_PROFILE' and try again; SPARTA runs only on LocalStack locally."
  fi
  if [ -n "${AWS_ACCESS_KEY_ID:-}" ] && [ "${AWS_ACCESS_KEY_ID}" != "test" ]; then
    fail "real AWS credentials are not allowed (AWS_ACCESS_KEY_ID is set). Unset it; the scripts use the fake key test/test."
  fi
  case "${AWS_ENDPOINT_URL:-http://localhost:4566}" in
    http://localhost:*|http://127.0.0.1:*) ;;
    *) fail "AWS_ENDPOINT_URL=${AWS_ENDPOINT_URL} is not LocalStack; only http://localhost:4566 is allowed." ;;
  esac
  unset AWS_SESSION_TOKEN || true
  export AWS_ACCESS_KEY_ID=test AWS_SECRET_ACCESS_KEY=test
  export AWS_REGION=eu-west-1 AWS_DEFAULT_REGION=eu-west-1
  export AWS_ENDPOINT_URL=http://localhost:4566
}

# version_at_least <found> <wanted>: same major version and not older.
version_at_least() {
  local found="${1#v}" wanted="${2#v}"
  [ "${found%%.*}" = "${wanted%%.*}" ] || return 1
  [ "$(printf '%s\n%s\n' "$wanted" "$found" | sort -t. -k1,1n -k2,2n -k3,3n | head -n1)" = "$wanted" ]
}

tool_version() {
  case "$1" in
    kind)      kind version 2>/dev/null | sed -n 's/^kind v\([0-9.]*\).*/\1/p' ;;
    kubectl)   kubectl version --client -o json 2>/dev/null | sed -n 's/.*"gitVersion": *"v\([0-9.]*\).*/\1/p' | head -n1 ;;
    helm)      helm version --template '{{.Version}}' 2>/dev/null | sed 's/^v//; s/[-+].*//' ;;
    terraform) terraform version 2>/dev/null | sed -n 's/^Terraform v\([0-9.]*\).*/\1/p' ;;
  esac
}

check_tools() {
  local problems="" tool var wanted found
  command -v docker >/dev/null || problems="$problems\n  docker: not found (install Docker Desktop or Docker Engine)"
  if command -v docker >/dev/null && ! docker compose version >/dev/null 2>&1; then
    problems="$problems\n  docker compose: not found (Docker Compose v2 is needed)"
  fi
  for tool in kind kubectl helm terraform; do
    var="$(upper "$tool")_VERSION"; wanted="${!var}"
    if ! command -v "$tool" >/dev/null; then
      problems="$problems\n  $tool: not found, wanted $wanted"
      continue
    fi
    found="$(tool_version "$tool")"
    if [ -z "$found" ] || ! version_at_least "$found" "$wanted"; then
      problems="$problems\n  $tool: found ${found:-unknown}, wanted $wanted (or a newer $wanted-compatible release)"
    fi
  done
  command -v tflocal >/dev/null || problems="$problems\n  tflocal: not found, wanted $TFLOCAL_VERSION (pip install terraform-local==$TFLOCAL_VERSION)"
  if [ -n "$problems" ]; then
    printf '[%s] FAILED: tools are missing or too old; nothing was changed.%b\n' "$SCRIPT_NAME" "$problems" >&2
    printf '[%s] Versions are pinned in deploy/local/versions.env; deploy/local/README.md shows how to install them.\n' "$SCRIPT_NAME" >&2
    exit 1
  fi
}

docker_running() {
  docker info --format '{{.ServerVersion}}' >/dev/null 2>&1 || fail "Docker is not running. Start Docker Desktop (or the Docker service) and try again."
}

is_windows() { case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) return 0 ;; *) return 1 ;; esac; }

cluster_exists() { kind get clusters 2>/dev/null | grep -qx "$CLUSTER"; }

# crane <args>: go-containerregistry's crane in a container on the kind network (the local registry is
# sparta-registry:5000 there), with this machine's registry logins as docker login wrote them (CI: ghcr.io). A
# credential helper (Docker Desktop's credsStore) can't run in the container: then crane gets no logins, which is
# enough for the local registry. It copies an image byte for byte: same digest.
crane() {
  local config="${DOCKER_CONFIG:-$HOME/.docker}"
  if grep -qs '"credsStore"\|"credHelpers"' "$config/config.json"; then
    config="$(mktemp -d)"
    echo '{}' >"$config/config.json"
  fi
  is_windows && config="$(cygpath -m "$config")"
  # Plain HTTP only for the local registry: --insecure also skips TLS checks, never wanted for ghcr.io.
  local insecure=""
  case " $* " in *" sparta-registry:5000/"*) insecure="--insecure" ;; esac
  MSYS_NO_PATHCONV=1 docker run --rm --network kind -v "$config:/docker-config:ro" \
    -e DOCKER_CONFIG=/docker-config "$CRANE_IMAGE" "$@" $insecure
}

# runs_digest <service> <sha256:digest>: the deployment and every pod that isn't on its way out (an old one may
# still be terminating after a rollout) run exactly that digest (PLT-09 smoke and rollback).
runs_digest() {
  local service="$1" digest="$2" image pods pod id
  image="$(k -n sparta get deployment "$service" \
    -o jsonpath="{.spec.template.spec.containers[?(@.name==\"$service\")].image}")"
  [ "${image##*@}" = "$digest" ] || { echo "$service is deployed as '$image', not $digest" >&2; return 1; }
  pods="$(k -n sparta get pods -l "app.kubernetes.io/name=$service" \
    -o go-template='{{range .items}}{{if not .metadata.deletionTimestamp}}{{.metadata.name}}{{"\n"}}{{end}}{{end}}')"
  [ -n "$pods" ] || { echo "no $service pod" >&2; return 1; }
  for pod in $pods; do
    id="$(k -n sparta get pod "$pod" -o jsonpath="{.status.containerStatuses[?(@.name==\"$service\")].imageID}")"
    [ "${id##*@}" = "$digest" ] || { echo "pod $pod runs ${id##*@}, not $digest" >&2; return 1; }
  done
}

random_password() {
  if command -v openssl >/dev/null; then openssl rand -hex 16; else od -An -N16 -tx1 /dev/urandom | tr -d ' \n'; fi
}

# The names of every password in .secrets.env.
secret_names() {
  echo POSTGRES_PASSWORD
  local svc
  for svc in $DATABASES; do
    echo "$(upper "$svc")_DB_APP_PASSWORD"
    echo "$(upper "$svc")_DB_MIGRATOR_PASSWORD"
  done
  for svc in $REDIS_STORES; do echo "REDIS_$(upper "$svc")_PASSWORD"; done
}
