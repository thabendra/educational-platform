#!/usr/bin/env bash
# Account's smoke tests (PLT-09 step 7): one check per flow Account takes part in so far (ACC-01, the JWKS).
# Run by deploy/ci/service-smoke.sh after Account is deployed on kind, on Account's own Service through kubectl
# port-forward (only the gateway is public, GW-01); exits 1 when a check fails.
#
#   kubectl -n sparta port-forward svc/account 18080:http &  services/account/smoke/smoke.sh http://localhost:18080
set -u
BASE="${1:?usage: smoke.sh <base URL, e.g. http://localhost:18080>}"
FAILED=0
ID="$(cat /proc/sys/kernel/random/uuid 2>/dev/null || python -c 'import uuid; print(uuid.uuid4())')"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

ok()  { echo "✅ $1"; }
bad() { echo "❌ $1: $2"; FAILED=$((FAILED + 1)); }

# get <expected status> <url>: sets STATUS, HEADERS (names lower case) and BODY; retried while a new pod warms up.
get() {
  local want="$1" url="$2" _
  for _ in 1 2 3 4 5; do
    STATUS="$(curl -sS -m 10 -H "X-Request-Id: $ID" -D "$TMP/headers" -o "$TMP/body" -w '%{http_code}' "$url" 2>"$TMP/error")"
    [ "$STATUS" = "$want" ] && break
    sleep 3
  done
  HEADERS="$(tr -d '\r' <"$TMP/headers" 2>/dev/null | sed 's/^[^:]*:/\L&/')"
  BODY="$(cat "$TMP/body" 2>/dev/null)"
  [ -s "$TMP/error" ] && BODY="$BODY$(cat "$TMP/error")"
}

# 1. Account started with its key set (up.sh made the Secret, the chart mounted it, KeySetLoader read it) and
#    publishes the signing key.
get 200 "$BASE/.well-known/jwks.json"
name="GET /.well-known/jwks.json lists an RS256 signing key"
if [ "$STATUS" != 200 ]; then
  bad "$name" "HTTP $STATUS, wanted 200; body: ${BODY:0:300}"
elif [[ "$BODY" != *'"alg":"RS256"'* || "$BODY" != *'"use":"sig"'* || "$BODY" != *'"kid":"'* ]]; then
  bad "$name" "no key with kid, alg RS256 and use sig; body: ${BODY:0:300}"
elif ! grep -q '^content-type: *application/jwk-set+json' <<<"$HEADERS"; then
  bad "$name" "Content-Type is not application/jwk-set+json; headers: $(grep '^content-type' <<<"$HEADERS")"
else
  ok "$name"
fi

# 2. The private key never leaves Account: no private member of an RSA JWK (RFC 7518 §6.3.2), no PEM.
name="the JWKS holds no private key part"
if [ "$STATUS" != 200 ]; then
  bad "$name" "no JWKS reply to check (HTTP $STATUS)"
elif grep -Eq '"(d|p|q|dp|dq|qi|oth)"[[:space:]]*:|PRIVATE KEY' <<<"$BODY"; then
  bad "$name" "the reply has a private key part"
else
  ok "$name"
fi

# 3. Readers may cache it for 300 s (account.jwks.max-age-sec): the gateway's cache the rotation waits for.
name="the JWKS may be cached: Cache-Control public, max-age=300"
if [ "$STATUS" != 200 ]; then
  bad "$name" "no JWKS reply to check (HTTP $STATUS)"
elif grep -Eq '^cache-control: *public, *max-age=300 *$' <<<"$HEADERS"; then
  ok "$name"
else
  bad "$name" "Cache-Control is '$(grep '^cache-control' <<<"$HEADERS" | cut -d: -f2- | sed 's/^ *//')'"
fi

# 4. Errors in the shared format (CON-03).
get 404 "$BASE/no-such-path"
name="an unknown path is 404 NOT_FOUND"
if [ "$STATUS" = 404 ] && [[ "$BODY" == *'"code":"NOT_FOUND"'* ]]; then
  ok "$name"
else
  bad "$name" "HTTP $STATUS, wanted 404 with '\"code\":\"NOT_FOUND\"'; body: ${BODY:0:300}"
fi

[ "$FAILED" = 0 ] || { echo "$FAILED smoke check(s) failed"; exit 1; }
