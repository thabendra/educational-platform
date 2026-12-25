#!/usr/bin/env bash
# The rollback drill (PLT-09, AC-11, NFR-MA-05): helm rollback of one service, then its smoke tests, within 10 minutes.
#   1. with --drill <image> (kind: a fresh CI cluster has no history): the service at main-green-prev, with the
#      others at main-green and its smoke tests (service-smoke.sh), then at main-green: a release to go back from
#   2. timed: helm rollback to the revision before (or --revision N), a check that the deployment and its pods run
#      that revision's digest, and the smoke tests; red when it takes longer than 10 minutes
# The database is never rolled back (migrations are expand, then contract), so the old version runs on the new schema.
#
#   deploy/ci/service-rollback.sh <service> [--drill <image, e.g. ghcr.io/owner/sparta-hello>] [--revision N]
#                                 [--context <kube context>] [--base-url <URL>]
#   defaults: the kind cluster (kind-sparta) and its ingress http://localhost:8080
set -u
. "$(dirname "$0")/../local/scripts/lib.sh"

LIMIT=600   # seconds (NFR-MA-05)
service="${1:-}"
[[ "$service" =~ ^[a-z][a-z0-9-]*$ ]] \
  || fail "usage: service-rollback.sh <service> [--drill <image>] [--revision N] [--context C] [--base-url URL]"
shift
image="" revision="" base="http://localhost:8080"
while [ $# -gt 0 ]; do
  case "$1" in
    --drill) image="${2:-}"; shift 2 ;;
    --revision) revision="${2:-}"; shift 2 ;;
    --context) CONTEXT="${2:-}"; shift 2 ;;
    --base-url) base="${2:-}"; shift 2 ;;
    *) fail "unknown argument '$1'" ;;
  esac
done
[ -z "$revision" ] || [[ "$revision" =~ ^[1-9][0-9]*$ ]] || fail "--revision needs a revision number, got '$revision'"
smoke="$ROOT/services/$service/smoke/smoke.sh"
[ -f "$smoke" ] || fail "services/$service/smoke/smoke.sh is missing: every deployed service has smoke tests (PLT-09)"
PY="$(command -v python3 || command -v python)" || fail "python is needed to read helm's JSON"
py() { "$PY" "$@" | tr -d '\r'; }   # Python on Windows ends its lines with \r\n


SUMMARY="${GITHUB_STEP_SUMMARY:-/dev/null}"

# 1. A release to go back from.
if [ -n "$image" ]; then
  load_versions
  prev="$(crane digest "$image:main-green-prev" 2>/dev/null)" \
    || fail "$image has no main-green-prev yet: it appears when main-green moves for the second time"
  green="$(crane digest "$image:main-green")" || fail "$image has no main-green"
  [ "$prev" != "$green" ] || fail "main-green-prev and main-green are the same digest ($green)"
  bash "$ROOT/deploy/ci/service-smoke.sh" "$service" "$image" "$prev" || fail "$service at main-green-prev"
  bash "$ROOT/deploy/local/scripts/deploy.sh" "$service" --image "$image@$green" || fail "$service at main-green"
  runs_digest "$service" "$green" || fail "$service does not run main-green"
fi

# revisions: "revision status digest" per line, oldest first; the digest from that revision's values (image.digest).
revisions() {
  local rev
  h history "$service" -n sparta -o json | py -c '
import json, sys
for r in json.load(sys.stdin): print(r["revision"], r["status"])' | while read -r rev status; do
    echo "$rev $status $(h get values "$service" -n sparta --revision "$rev" -a -o json \
      | py -c 'import json, sys; print((json.load(sys.stdin).get("image") or {}).get("digest") or "-")')"
  done
}
before="$(revisions)" || fail "$service has no Helm release"
current="$(echo "$before" | tail -n 1)"
if [ -z "$revision" ]; then
  # The last good one before the current: a failed upgrade is never a revision to go back to.
  revision="$(echo "$before" | sed '$d' | awk '$2 == "superseded" { r = $1 } END { print r }')"
  [ -n "$revision" ] || fail "$service has no earlier good revision to go back to"
fi
target="$(echo "$before" | awk -v r="$revision" '$1 == r { print $3 }')"
[ -n "$target" ] || fail "$service has no revision $revision"
[[ "$target" =~ ^sha256:[0-9a-f]{64}$ ]] || fail "revision $revision has no image digest in its values"
say "rollback of $service from revision ${current%% *} (${current##* }) to $revision ($target)"

# 2. Timed: the rollback, the digest check and the smoke tests.
start="$(date +%s)"
h rollback "$service" "$revision" -n sparta --wait --timeout 10m >/dev/null || fail "helm rollback to $revision"
runs_digest "$service" "$target" || fail "after the rollback $service does not run revision $revision's digest"
rc=0; out="$(bash "$smoke" "$base" 2>&1)" || rc=$?
took=$(( $(date +%s) - start ))
printf '%s\n' "$out"
last="$(h history "$service" -n sparta --max 1 -o json | py -c '
import json, sys; r = json.load(sys.stdin)[-1]; print(r["status"] + ": " + r["description"])')"

time="$((took / 60))m$((took % 60))s"
{
  echo "### Rollback drill: $service"; echo
  echo "| | |"; echo "|---|---|"
  echo "| From | revision ${current%% *} \`${current##* }\` |"
  echo "| To | revision $revision \`$target\` |"
  echo "| Helm | $last |"
  echo "| Rollback + smoke tests | $time (limit 10m) |"
  echo; printf '%s\n' "$out" | sed 's/^/    /'; echo
} >>"$SUMMARY"
[ "$last" = "deployed: Rollback to $revision" ] || fail "helm history ends with '$last', not a rollback to $revision"
[ "$rc" = 0 ] || fail "the smoke tests of $service failed after the rollback"
[ "$took" -le "$LIMIT" ] || fail "the rollback took $time, more than 10 minutes (NFR-MA-05)"
say "rollback of $service to revision $revision passed in $time"
