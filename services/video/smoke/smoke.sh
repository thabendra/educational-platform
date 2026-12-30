#!/usr/bin/env bash
# Video's smoke tests (PLT-09 step 7). Video has no API yet (VID-02 brings the first), so deploy/ci/service-smoke.sh
# port-forwards its management port, svc/video-management (the line below says so), instead of the http port. Once
# Video serves an API, this line goes and the checks move to the http port.
# smoke-port: management
# Ready means its database answers and the migrations ran (the Flyway Job before the deploy). The resync of vendor_copy
# (VID-01) shows the rest: Video calls Account's AccountSyncService through the mesh (its client policy), pages
# through it and writes the copy.
#
#   kubectl -n sparta port-forward svc/video-management 18080:management &  services/video/smoke/smoke.sh http://localhost:18080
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

check "Video is live" 200 '"status":"UP"' "$BASE/actuator/health/liveness"
check "Video is ready (its database answers, the migrations ran)" 200 '"status":"UP"' "$BASE/actuator/health/readiness"
check "the info endpoint answers" 200 '{' "$BASE/actuator/info"
check "only the platform's endpoints are open on the management port (no env)" 404 '' "$BASE/actuator/env"

# The vendor copy's resync (VID-01): started by hand (202), or already running (409: the start-up run, when the copy
# was empty); then the job list shows it succeeded, which needs the gRPC call to Account through the mesh.
JOB=video.resync-vendor-copy
status="$(curl -sS -m 10 -o /dev/null -w '%{http_code}' -X POST "$BASE/actuator/resync/vendor_copy" 2>&1)"
if [ "$status" = 202 ] || [ "$status" = 409 ]; then
  echo "✅ the vendor copy's resync starts (HTTP $status)"
else
  echo "❌ the vendor copy's resync starts: HTTP $status, wanted 202 or 409"
  FAILED=$((FAILED + 1))
fi
succeeded=""
for _ in $(seq 1 30); do
  jobs="$(curl -sS -m 10 "$BASE/actuator/jobs" 2>&1)"
  if grep -q "\"name\":\"$JOB\",\"cron\":\"[^\"]*\",\"lastSuccessAt\":\"" <<<"$jobs"; then succeeded=1; break; fi
  sleep 2
done
if [ -n "$succeeded" ]; then
  echo "✅ the vendor copy's resync from Account succeeded (gRPC through the mesh)"
else
  echo "❌ the vendor copy's resync from Account succeeded: no lastSuccessAt for $JOB; jobs: ${jobs:0:400}"
  FAILED=$((FAILED + 1))
fi

[ "$FAILED" = 0 ] || { echo "$FAILED smoke check(s) failed"; exit 1; }
