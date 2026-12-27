#!/usr/bin/env bash
# The gateway's smoke tests (PLT-09 step 7), through the cluster's one Ingress like a user (GW-01).
# Run by deploy/ci/service-smoke.sh after the gateway is deployed on kind; exits 1 when a check fails.
# The routes and their checks come with GW-01's next steps; this checks the way in.
#
#   services/gateway/smoke/smoke.sh [base URL]      default http://localhost:8080 (the kind ingress)
set -u
BASE="${1:-http://localhost:8080}"
FAILED=0

# check <name> <expected status> <text the body contains> <curl args...>
check() {
  local name="$1" want="$2" text="$3" body status i
  shift 3
  for i in 1 2 3 4 5; do   # the first requests after a rollout may still meet a pod that is warming up
    body="$(curl -sS -m 10 -w '\n%{http_code}' "$@" 2>&1)"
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

# ingress-nginx's own 404 is an HTML page; the gateway's is the JSON error body of CON-03, so this shows the Ingress
# reaches the gateway.
check "the Ingress sends requests to the gateway" 404 '"code":"NOT_FOUND"' "$BASE/v1/nothing"

[ "$FAILED" = 0 ] || { echo "$FAILED smoke check(s) failed"; exit 1; }
