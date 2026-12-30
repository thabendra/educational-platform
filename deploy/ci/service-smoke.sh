#!/usr/bin/env bash
# A service's smoke stage on kind (PLT-09 step 7, AC-10), after its image job on main. On a cluster from up.sh:
#   1. every other service with a chart at its last green image (the GHCR tag main-green, resolved to a digest);
#      one without main-green yet is skipped (stub images for those come with A-30). Without Account's bootstrap Job
#      (ACC-21): the chart is this commit's, the image may be older than the Job's profile and would never exit, and
#      no other service's smoke needs the Super Admin; Account's own smoke (step 2) runs it
#   2. this service at exactly the digest the image job pushed (deploy.sh --image: copied unchanged; Helm rolls a
#      release that never gets ready back by itself, AC-12), then a check that the pods run that digest
#   3. its smoke tests: services/<service>/smoke/smoke.sh. The gateway's through the Ingress at localhost:8080, like
#      a user; any other service's on its own Service through kubectl port-forward, since only the gateway is
#      public (A-20, GW-01). A service with no API (the Worker) says "# smoke-port: management" in its smoke.sh: then
#      the port-forward is to svc/<service>-management, the only port it serves
#   4. with --promote, when they passed: main-green-prev := main-green, main-green := this digest (rollback.yml
#      goes back to main-green-prev)
#
#   deploy/ci/service-smoke.sh <service> <image, e.g. ghcr.io/owner/sparta-hello> <sha256:digest> [--promote]
# Needs docker login to the image's registry (crane reads it), and kind, kubectl, helm (install-kind-tools.sh).
set -u
. "$(dirname "$0")/../local/scripts/lib.sh"

service="${1:-}" image="${2:-}" digest="${3:-}" promote="${4:-}"
[ -n "$service" ] && [ -n "$image" ] && [[ "$digest" =~ ^sha256:[0-9a-f]{64}$ ]] \
  || fail "usage: service-smoke.sh <service> <image> <sha256:digest> [--promote]"
smoke="$ROOT/services/$service/smoke/smoke.sh"
[ -f "$smoke" ] || fail "services/$service/smoke/smoke.sh is missing: every deployed service has smoke tests (PLT-09)"
load_versions
registry="${image%/sparta-*}"    # ghcr.io/<owner>
SUMMARY="${GITHUB_STEP_SUMMARY:-/dev/null}"
{ echo "### Smoke on kind: $service"; echo; echo "| Service | Image |"; echo "|---|---|"; } >>"$SUMMARY"

# 1. The others at main-green.
for chart in "$ROOT"/services/*/chart; do
  other="$(basename "$(dirname "$chart")")"
  case "$other" in "$service"|_*) continue ;; esac
  if green="$(crane digest "$registry/sparta-$other:main-green" 2>/dev/null)"; then
    bash "$ROOT/deploy/local/scripts/deploy.sh" "$other" --image "$registry/sparta-$other@$green" \
      --set bootstrap.adminEmail= || fail "$other at main-green"
    echo "| $other | main-green \`$green\` |" >>"$SUMMARY"
  else
    say "$other has no main-green image yet: not deployed"
    echo "| $other | not deployed (no main-green yet) |" >>"$SUMMARY"
  fi
done

# 2. This service at exactly that digest.
bash "$ROOT/deploy/local/scripts/deploy.sh" "$service" --image "$image@$digest" || fail "deploy $service@$digest"
runs_digest "$service" "$digest" || fail "$service does not run $digest"
echo "| **$service** | this commit \`$digest\` |" >>"$SUMMARY"

# 3. Its smoke tests.
base=http://localhost:8080
if [ "$service" != gateway ]; then
  forward_log="$(mktemp)"
  target="svc/$service" port=http
  if grep -q '^# smoke-port: management$' "$smoke"; then
    target="svc/$service-management" port=management
  fi
  k -n sparta port-forward "$target" "18080:$port" >"$forward_log" 2>&1 &
  forward=$!
  trap 'kill "$forward" 2>/dev/null' EXIT
  up=""
  for _ in $(seq 1 30); do curl -s -o /dev/null -m 2 http://localhost:18080/ && { up=1; break; }; sleep 1; done
  [ -n "$up" ] || fail "the port-forward to $target in namespace sparta did not start: $(cat "$forward_log")"
  base=http://localhost:18080
fi
rc=0; out="$(bash "$smoke" "$base" 2>&1)" || rc=$?
printf '%s\n' "$out"
{ echo; printf '%s\n' "$out" | sed 's/^/    /'; echo; } >>"$SUMMARY"
[ "$rc" = 0 ] || fail "the smoke tests of $service failed"

# 4. main-green.
if [ "$promote" = --promote ]; then
  previous="$(crane digest "$image:main-green" 2>/dev/null || true)"
  if [ -n "$previous" ] && [ "$previous" != "$digest" ]; then
    crane tag "$image@$previous" main-green-prev >/dev/null || fail "tag main-green-prev"
  fi
  crane tag "$image@$digest" main-green >/dev/null || fail "tag main-green"
  [ "$(crane digest "$image:main-green")" = "$digest" ] || fail "main-green did not move to $digest"
  say "main-green is $digest${previous:+ (main-green-prev: $previous)}"
  echo "main-green → \`$digest\`${previous:+, main-green-prev → \`$previous\`}" >>"$SUMMARY"
fi
say "smoke of $service passed"
