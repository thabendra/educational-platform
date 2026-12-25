#!/usr/bin/env bash
# A service's smoke stage on kind (PLT-09 step 7, AC-10), after its image job on main. On a cluster from up.sh:
#   1. every other service with a chart at its last green image (the GHCR tag main-green, resolved to a digest);
#      one without main-green yet is skipped (stub images for those come with A-30)
#   2. this service at exactly the digest the image job pushed (deploy.sh --image: copied unchanged; Helm rolls a
#      release that never gets ready back by itself, AC-12), then a check that the pods run that digest
#   3. its smoke tests: services/<service>/smoke/smoke.sh through the ingress at localhost:8080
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
    bash "$ROOT/deploy/local/scripts/deploy.sh" "$other" --image "$registry/sparta-$other@$green" || fail "$other at main-green"
    echo "| $other | main-green \`$green\` |" >>"$SUMMARY"
  else
    say "$other has no main-green image yet: not deployed"
    echo "| $other | not deployed (no main-green yet) |" >>"$SUMMARY"
  fi
done

# 2. This service at exactly that digest.
bash "$ROOT/deploy/local/scripts/deploy.sh" "$service" --image "$image@$digest" || fail "deploy $service@$digest"
running="$(k -n sparta get deployment "$service" \
  -o jsonpath="{.spec.template.spec.containers[?(@.name==\"$service\")].image}")"
[ "$running" = "localhost:5001/$service@$digest" ] || fail "$service runs '$running', not $digest"
# Every pod that isn't on its way out (an old one may still be terminating after the rollout).
pods="$(k -n sparta get pods -l "app.kubernetes.io/name=$service" -o go-template='{{range .items}}{{if not .metadata.deletionTimestamp}}{{.metadata.name}}{{"\n"}}{{end}}{{end}}')"
[ -n "$pods" ] || fail "no $service pod"
for pod in $pods; do
  id="$(k -n sparta get pod "$pod" -o jsonpath="{.status.containerStatuses[?(@.name==\"$service\")].imageID}")"
  [ "${id##*@}" = "$digest" ] || fail "pod $pod runs ${id##*@}, not $digest"
done
echo "| **$service** | this commit \`$digest\` |" >>"$SUMMARY"

# 3. Its smoke tests.
rc=0; out="$(bash "$smoke" http://localhost:8080 2>&1)" || rc=$?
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
