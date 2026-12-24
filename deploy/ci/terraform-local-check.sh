#!/usr/bin/env bash
# envs/local is repeatable (PLT-10 AC-5, NFR-MA-07): apply it with tflocal on a fresh LocalStack, then plan again;
# the second plan must show no changes. Then messaging-check.py proves the topics and queues on that LocalStack
# (PLT-12 AC-2, AC-3, AC-4; needs the AWS CLI). Runs in infra.yml and on a laptop:
#
#   deploy/ci/terraform-local-check.sh
#
# Needs docker, terraform and tflocal (the versions in deploy/local/versions.env). Its own LocalStack container
# (sparta-ci-localstack, port $LOCALSTACK_PORT, default 4567), so a running local environment (4566) is not
# touched; the container is removed at the end. The tree is copied first: the laptop's envs/local state and
# .terraform stay as they are. Providers come from $TF_PLUGIN_CACHE_DIR (CI caches it).
. "$(dirname "$0")/../local/scripts/lib.sh"
set +e
load_versions

PORT="${LOCALSTACK_PORT:-4567}"
NAME=sparta-ci-localstack
SUMMARY="${GITHUB_STEP_SUMMARY:-}"
export TF_PLUGIN_CACHE_DIR="${TF_PLUGIN_CACHE_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/terraform-plugins}"
export TF_IN_AUTOMATION=1 AWS_ENDPOINT_URL="http://localhost:$PORT"
mkdir -p "$TF_PLUGIN_CACHE_DIR"

report() {  # report <exit code> <output>
  local mark="✅"; [ "$1" = 0 ] || mark="❌"
  local text; text="$(printf '### Terraform: envs/local on LocalStack, apply then plan (no changes) %s\n\n```\n%s\n```\n' "$mark" \
    "$(printf '%s' "$2" | tail -40)")"
  printf '%s\n' "$text"
  if [ -n "$SUMMARY" ]; then printf '%s\n\n' "$text" >>"$SUMMARY"; fi
}

work="$(mktemp -d)"
cleanup() { docker rm -f "$NAME" >/dev/null 2>&1; rm -rf "$work"; }
trap cleanup EXIT

mkdir -p "$work/envs/local"
cp "$ROOT/deploy/terraform/envs/local/"*.tf "$ROOT/deploy/terraform/envs/local/.terraform.lock.hcl" "$work/envs/local/"
cp -R "$ROOT/deploy/terraform/modules" "$work/modules"
rm -f "$work/envs/local/localstack_providers_override.tf"

docker rm -f "$NAME" >/dev/null 2>&1
docker run -d --name "$NAME" -p "127.0.0.1:$PORT:4566" -e PERSISTENCE=0 -e AWS_DEFAULT_REGION=eu-west-1 \
  -e LOCALSTACK_AUTH_TOKEN="${LOCALSTACK_AUTH_TOKEN:-}" "$LOCALSTACK_IMAGE" >/dev/null || {
  report 1 "LocalStack ($LOCALSTACK_IMAGE) did not start"; exit 1; }
for _ in $(seq 1 60); do
  curl -fs "$AWS_ENDPOINT_URL/_localstack/health" >/dev/null 2>&1 && break
  sleep 2
done
curl -fs "$AWS_ENDPOINT_URL/_localstack/health" >/dev/null 2>&1 || {
  report 1 "LocalStack did not become healthy:
$(docker logs "$NAME" 2>&1 | tail -20)"; exit 1; }

cd "$work/envs/local" || exit 1
log="$work/log"
run() { echo "\$ tflocal $*" >>"$log"; tf "$@" -no-color >>"$log" 2>&1; }

run init -input=false -lockfile=readonly || { report 1 "$(cat "$log")"; exit 1; }
run apply -input=false -auto-approve || { report 1 "$(cat "$log")"; exit 1; }
# -detailed-exitcode: 0 no changes, 2 changes (the modules are not repeatable), 1 error.
run plan -input=false -detailed-exitcode
status=$?
case $status in
  0) report 0 "$(grep -E '^(Apply complete|No changes)' "$log")" ;;
  2) report 1 "The second plan wants changes (a module is not repeatable):
$(sed -n '/^\$ tflocal plan/,$p' "$log")" ;;
  *) report 1 "$(cat "$log")" ;;
esac
[ "$status" = 0 ] || exit 1

# PLT-12: the messaging topology behaves as topology.json says (filters, raw delivery, redrive), on this LocalStack.
py=python3
"$py" -c "import sys" 2>/dev/null || py=python
"$py" "$ROOT/deploy/ci/messaging-check.py" --endpoint "$AWS_ENDPOINT_URL" ${SUMMARY:+--summary "$SUMMARY"}
