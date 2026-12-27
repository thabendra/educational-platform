#!/usr/bin/env bash
# hello's smoke tests (PLT-09 step 7): one check per flow hello takes part in.
# Run by deploy/ci/service-smoke.sh after hello is deployed on kind, on hello's own Service through kubectl
# port-forward (only the gateway is public, GW-01); exits 1 when a check fails.
#
#   kubectl -n sparta port-forward svc/hello 18080:http &  services/hello/smoke/smoke.sh http://localhost:18080
set -u
BASE="${1:?usage: smoke.sh <base URL, e.g. http://localhost:18080>}"
FAILED=0
ID="$(cat /proc/sys/kernel/random/uuid 2>/dev/null || python -c 'import uuid; print(uuid.uuid4())')"

# check <name> <expected status> <text the body contains> <curl args...>
check() {
  local name="$1" want="$2" text="$3" body status i
  shift 3
  for i in 1 2 3 4 5; do   # the first requests after a rollout may still meet a pod that is warming up
    body="$(curl -sS -m 10 -H "X-Request-Id: $ID" -w '\n%{http_code}' "$@" 2>&1)"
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
  LAST_BODY="$body"
}

check "GET /hello answers" 200 '"message":"Hello from SPARTA"' "$BASE/hello"
check "a ping is saved (PostgreSQL, the migrations ran)" 201 '"note":"smoke"' \
  -X POST -H 'Content-Type: application/json' -d '{"note":"smoke"}' "$BASE/hello/pings"
ping_id="$(printf '%s' "$LAST_BODY" | sed -n 's/.*"id":"\([0-9a-f-]*\)".*/\1/p')"
check "the saved ping reads back" 200 "\"id\":\"$ping_id\"" "$BASE/hello/pings/${ping_id:-none}"
check "an unknown path is 404 NOT_FOUND" 404 '"code":"NOT_FOUND"' "$BASE/hello/no-such-path"
check "GET /hello/grpc: hello calls its own gRPC method (CON-02)" 200 '"message":"Hello, smoke"' \
  "$BASE/hello/grpc?name=smoke"

[ "$FAILED" = 0 ] || { echo "$FAILED smoke check(s) failed"; exit 1; }
