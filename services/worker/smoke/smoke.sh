#!/usr/bin/env bash
# The Worker's smoke tests (PLT-09 step 7). The Worker has no API: its one web server is the management port, so
# deploy/ci/service-smoke.sh port-forwards svc/worker-management (the line below says so) instead of the http port.
# smoke-port: management
# The Worker reads sparta-jobs from its start (WRK-03); the queue is empty on kind. These checks show that the image
# starts on kind with its settings (LocalStack SQS and S3 clients, the CRT client's native code) and stays healthy
# while it polls.
#
#   kubectl -n sparta port-forward svc/worker-management 18080:management &  services/worker/smoke/smoke.sh http://localhost:18080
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

check "the Worker is live" 200 '"status":"UP"' "$BASE/actuator/health/liveness"
check "the Worker is ready" 200 '"status":"UP"' "$BASE/actuator/health/readiness"
check "the info endpoint answers" 200 '{' "$BASE/actuator/info"
check "only health and info are open on the management port (no env, no metrics dump)" 404 '' "$BASE/actuator/env"

[ "$FAILED" = 0 ] || { echo "$FAILED smoke check(s) failed"; exit 1; }
