#!/usr/bin/env bash
# The gateway's smoke tests (PLT-09 step 7), through the cluster's one Ingress like a user (GW-01).
# Run by deploy/ci/service-smoke.sh after the gateway is deployed on kind; exits 1 when a check fails.
# The way in (GW-01), the token check (GW-02), the rate limits (GW-03) and no token in a socket's URL (GW-04).
#
#   services/gateway/smoke/smoke.sh [base URL]      default http://localhost:8080 (the kind ingress)
set -u
BASE="${1:-http://localhost:8080}"
FAILED=0

# check <name> <expected status> <text the body contains> <curl args...>
check() {
  local name="$1" want="$2" text="$3" body status
  shift 3
  for _ in 1 2 3 4 5; do   # the first requests after a rollout may still meet a pod that is warming up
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

# GW-02: a bearer route checks the token. A 401 also shows the gateway holds Account's public keys (fetched through
# the mesh, deploy/platform/allowed-calls.yaml): with none it would answer 503 before reading any token.
# The whole header line (curl -i ends each with \r): "Bearer" alone, not the invalid_token one.
check "a bearer route without a token is 401, WWW-Authenticate: Bearer" 401 $'WWW-Authenticate: Bearer\r' \
  -i -X POST -H 'Content-Type: application/json' -d '{}' "$BASE/v1/graphql"
check "a bearer route with a bad token is 401 invalid_token" 401 'WWW-Authenticate: Bearer error="invalid_token"' \
  -i -X POST -H 'Content-Type: application/json' -H 'Authorization: Bearer eyJhbGciOiJSUzI1NiIsImtpZCI6Im5vIn0.e30.c2ln' \
  -d '{}' "$BASE/v1/graphql"
check "the refusal is the shared error format" 401 '"code":"AUTH_REQUIRED"' \
  -X POST -H 'Content-Type: application/json' -d '{}' "$BASE/v1/graphql"

# GW-03: the rate limits. Login's limit is 20 per IP a minute (account.login.per-ip-per-min); the gateway says it on
# whatever Account answers an empty body, so only the headers are checked.
headers="$(curl -sS -m 10 -o /dev/null -D - -X POST -H 'Content-Type: application/json' -d '{}' "$BASE/v1/auth/login")"
if [[ "$headers" == *$'RateLimit-Limit: 20\r'* ]] && [[ "$headers" == *'RateLimit-Remaining: '* ]]; then
  echo "✅ a limited route says its limit and what is left"
else
  echo "❌ a limited route says its limit and what is left: headers: ${headers:0:500}"
  FAILED=$((FAILED + 1))
fi
# 10 sign-up starts from one IP a minute (account.signup.per-ip-per-min); the 11th never reaches Account. An empty
# body: Account refuses it, no email is sent. A rerun within the minute is refused from the first: the same result.
for _ in $(seq 10); do
  curl -sS -m 10 -o /dev/null -X POST -H 'Content-Type: application/json' -d '{}' "$BASE/v1/signups" || true
done
check "the 11th sign-up start from one IP in a minute is 429, Retry-After" 429 'Retry-After:' \
  -i -X POST -H 'Content-Type: application/json' -d '{}' "$BASE/v1/signups"
check "the refusal is RATE_LIMITED" 429 '"code":"RATE_LIMITED"' \
  -X POST -H 'Content-Type: application/json' -d '{}' "$BASE/v1/signups"

# GW-04: no token in a URL. The gateway refuses a query string on the chat socket and the notification stream before
# the token check and any upgrade, so this holds whether Chat and Notification run yet or not.
check "a WebSocket upgrade with ?token= is 400 FIELD_INVALID, no upgrade" 400 '"field":"token"' \
  -H 'Connection: Upgrade' -H 'Upgrade: websocket' -H 'Sec-WebSocket-Version: 13' \
  -H 'Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==' "$BASE/v1/chat/ws?token=abc"
check "the notification stream with ?token= is 400 FIELD_INVALID" 400 '"code":"FIELD_INVALID"' \
  -H 'Accept: text/event-stream' "$BASE/v1/notifications/stream?token=abc"

[ "$FAILED" = 0 ] || { echo "$FAILED smoke check(s) failed"; exit 1; }
