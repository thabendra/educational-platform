#!/usr/bin/env bash
# Engagement's smoke tests (PLT-09 step 7). Engagement has no API yet (ENG-02 brings the first), so
# deploy/ci/service-smoke.sh port-forwards its management port, svc/engagement-management (the line below says so),
# instead of the http port. Once Engagement serves an API, this line goes and the checks move to the http port.
# smoke-port: management
# Ready means its database answers and the migrations ran (the Flyway Job before the deploy). The copies' resyncs
# (ENG-01) show the rest: Engagement calls Account's AccountSyncService and Video's VideoSyncService through the mesh
# (its client policies), pages through them and writes user_copy and video_copy.
#
#   kubectl -n sparta port-forward svc/engagement-management 18080:management &  services/engagement/smoke/smoke.sh http://localhost:18080
set -u
BASE="${1:?usage: smoke.sh <base URL of the management port, e.g. http://localhost:18080>}"
FAILED=0

# check <name> <expected status> <text the body contains> <url>
check() {
  local name="$1" want="$2" text="$3" url="$4" body status
  for _ in 1 2 3 4 5; do   # the first requests after a rollout may still meet a pod that is warming up
    body="$(curl -sS -m 10 -w '\n%{http_code}' "$url" 2>&1)"
    status="${body##*$'\n'}"; body="${body%$'\n'*}"
    [ "$status" = "$want" ] && [[ "$body" == *"$text"* ]] && break
    sleep 3
  done
  if [ "$status" = "$want" ] && [[ "$body" == *"$text"* ]]; then
    echo "✅ $name"
  else
    echo "❌ $name: HTTP $status, wanted $want with '$text'; body: ${body:0:300}"
    FAILED=$((FAILED + 1))
  fi
}

check "Engagement is live" 200 '"status":"UP"' "$BASE/actuator/health/liveness"
check "Engagement is ready (its database answers, the migrations ran)" 200 '"status":"UP"' "$BASE/actuator/health/readiness"
check "the info endpoint answers" 200 '{' "$BASE/actuator/info"
check "only the platform's endpoints are open on the management port (no env)" 404 '' "$BASE/actuator/env"

# The copies' resyncs (ENG-01): started by hand (202), or already running (409: the start-up run, when the copy was
# empty); then the job list shows each succeeded, which needs the gRPC call through the mesh.
for copy in user_copy video_copy; do
  JOB="engagement.resync-${copy//_/-}"
  status="$(curl -sS -m 10 -o /dev/null -w '%{http_code}' -X POST "$BASE/actuator/resync/$copy" 2>&1)"
  if [ "$status" = 202 ] || [ "$status" = 409 ]; then
    echo "✅ the $copy resync starts (HTTP $status)"
  else
    echo "❌ the $copy resync starts: HTTP $status, wanted 202 or 409"
    FAILED=$((FAILED + 1))
  fi
  succeeded=""
  for _ in $(seq 1 30); do
    jobs="$(curl -sS -m 10 "$BASE/actuator/jobs" 2>&1)"
    if grep -q "\"name\":\"$JOB\",\"cron\":\"[^\"]*\",\"lastSuccessAt\":\"" <<<"$jobs"; then succeeded=1; break; fi
    sleep 2
  done
  if [ -n "$succeeded" ]; then
    echo "✅ the $copy resync succeeded (gRPC through the mesh)"
  else
    echo "❌ the $copy resync succeeded: no lastSuccessAt for $JOB; jobs: ${jobs:0:400}"
    FAILED=$((FAILED + 1))
  fi
done

[ "$FAILED" = 0 ] || { echo "$FAILED smoke check(s) failed"; exit 1; }
