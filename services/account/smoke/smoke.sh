#!/usr/bin/env bash
# Account's smoke tests (PLT-09 step 7): one check per flow Account takes part in so far (ACC-01 the JWKS, ACC-03
# start sign-up, whose code is read back from LocalStack SES at $LOCALSTACK_URL, default http://localhost:4566,
# ACC-02 refresh, ACC-05 resend, ACC-04 verify, ACC-06 login, ACC-07 logout, ACC-08 to ACC-10 password reset, ACC-15 invite link,
# ACC-21 the Super Admin's bootstrap Job).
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

# 5-7. Start sign-up (ACC-03): Account Redis, the users table (V1, V2) and SES in LocalStack together. A new
#      address each run, so runs never share a cooldown; the pending sign-up simply ends after 24 h.
EMAIL="smoke-${ID:0:8}@example.test"
KEY="$(cat /proc/sys/kernel/random/uuid 2>/dev/null || python -c 'import uuid; print(uuid.uuid4())')"
SIGNUP="{\"firstName\":\"Smoke\",\"lastName\":\"Test\",\"username\":\"smoke_${ID:0:8}\",\"email\":\"$EMAIL\",
\"password\":\"Smoke1234\",\"passwordConfirm\":\"Smoke1234\"}"
SES="${LOCALSTACK_URL:-http://localhost:4566}/_aws/ses"   # up.sh publishes LocalStack there

# post_signup: sets STATUS and BODY for POST /v1/signups with the same body and Idempotency-Key.
post_signup() {
  STATUS="$(curl -sS -m 15 -X POST -H "X-Request-Id: $ID" -H "Idempotency-Key: $KEY" \
    -H 'Content-Type: application/json' -d "$SIGNUP" -o "$TMP/body" -w '%{http_code}' "$BASE/v1/signups" \
    2>"$TMP/error")"
  BODY="$(cat "$TMP/body" 2>/dev/null)"
  [ -s "$TMP/error" ] && BODY="$BODY$(cat "$TMP/error")"
}

# emails_to: how many emails LocalStack's SES has sent to $EMAIL, and the last code (6 digits) in them.
emails_to() {
  local all
  all="$(curl -sS -m 10 "$SES" 2>/dev/null)"
  SENT="$(grep -o "\"ToAddresses\": *\[\"$EMAIL\"\]" <<<"$all" | wc -l | tr -d ' ')"
  CODE="$(tr -d '\n' <<<"$all" | grep -o "\"ToAddresses\": *\[\"$EMAIL\"\][^}]*}[^}]*code is [0-9]\{6\}" \
    | grep -o 'code is [0-9]\{6\}' | tail -1 | grep -o '[0-9]\{6\}')"
}

post_signup
name="POST /v1/signups is 202 with a signupId and the masked email"
if [ "$STATUS" = 202 ] && [[ "$BODY" == *'"signupId":"'* && "$BODY" == *'"emailMasked":"s****@example.test"'* ]]; then
  ok "$name"
  FIRST="$BODY"
else
  bad "$name" "HTTP $STATUS, wanted 202; body: ${BODY:0:300}"
  FIRST=""
fi

name="the code arrives in LocalStack SES: one email with a 6-digit code"
for _ in 1 2 3 4 5; do
  emails_to
  [ "$SENT" -ge 1 ] && break
  sleep 2
done
if [ "$SENT" = 1 ] && [ -n "$CODE" ]; then
  ok "$name"
else
  bad "$name" "$SENT emails to the smoke address, code '${CODE}'; is SES at $SES?"
fi

post_signup
emails_to
name="the same Idempotency-Key again: the same 202 and still one email"
if [ "$STATUS" = 202 ] && [ -n "$FIRST" ] && [ "$BODY" = "$FIRST" ] && [ "$SENT" = 1 ]; then
  ok "$name"
else
  bad "$name" "HTTP $STATUS, same body: $([ "$BODY" = "$FIRST" ] && echo yes || echo no), $SENT emails"
fi

# 8-9. Refresh (ACC-02): the endpoint, Account Redis and the error format together. Login comes with ACC-06, so no
#      real session exists here: a well-formed token no session has is an ended session, a short one a bad field.
# refresh <body>: sets STATUS and BODY.
refresh() {
  local _
  for _ in 1 2 3 4 5; do
    STATUS="$(curl -sS -m 10 -H "X-Request-Id: $ID" -H 'Content-Type: application/json' -d "$1" -o "$TMP/body" \
      -w '%{http_code}' "$BASE/v1/auth/refresh" 2>"$TMP/error")"
    [ "$STATUS" != 000 ] && [ "${STATUS:0:1}" != 5 ] && break
    sleep 3
  done
  BODY="$(cat "$TMP/body" 2>/dev/null)"
  [ -s "$TMP/error" ] && BODY="$BODY$(cat "$TMP/error")"
}

refresh '{"refreshToken":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA","active":false}'
name="a refresh token no session has is 401 SESSION_EXPIRED"
if [ "$STATUS" = 401 ] && [[ "$BODY" == *'"code":"SESSION_EXPIRED"'* ]]; then
  ok "$name"
else
  bad "$name" "HTTP $STATUS, wanted 401 with '\"code\":\"SESSION_EXPIRED\"'; body: ${BODY:0:300}"
fi

refresh '{"refreshToken":"too-short1","active":true}'
name="a refresh token that is not 43 base64url characters is 400 FIELD_INVALID"
if [ "$STATUS" = 400 ] && [[ "$BODY" == *'"code":"FIELD_INVALID"'* ]] && [[ "$BODY" == *'"field":"refreshToken"'* ]]; then
  ok "$name"
else
  bad "$name" "HTTP $STATUS, wanted 400 FIELD_INVALID on refreshToken; body: ${BODY:0:300}"
fi

# 10-11. Resend the code (ACC-05): resend_code in Account Redis, the users table and the error format together. Right
#        after the start the 60 s cooldown runs, so the answer is 429 and no second email goes out.
# post_resend <signupId>: sets STATUS and BODY for POST /v1/signups/<signupId>/resend.
post_resend() {
  STATUS="$(curl -sS -m 15 -X POST -H "X-Request-Id: $ID" -o "$TMP/body" -w '%{http_code}' \
    "$BASE/v1/signups/$1/resend" 2>"$TMP/error")"
  BODY="$(cat "$TMP/body" 2>/dev/null)"
  [ -s "$TMP/error" ] && BODY="$BODY$(cat "$TMP/error")"
}

SIGNUP_ID="$(grep -o '"signupId":"[^"]*"' <<<"$FIRST" | cut -d'"' -f4)"
post_resend "${SIGNUP_ID:-none}"
emails_to
name="a resend right after the start is 429 RESEND_TOO_SOON with retryAfterSec, and no second email"
if [ "$STATUS" = 429 ] && [[ "$BODY" == *'"code":"RESEND_TOO_SOON"'* && "$BODY" == *'"retryAfterSec":'* ]] \
  && [ "$SENT" = 1 ]; then
  ok "$name"
else
  bad "$name" "HTTP $STATUS for sign-up '${SIGNUP_ID}', $SENT emails; body: ${BODY:0:300}"
fi

post_resend "$(cat /proc/sys/kernel/random/uuid 2>/dev/null || python -c 'import uuid; print(uuid.uuid4())')"
name="a resend for a sign-up that does not exist is 404 SIGNUP_NOT_FOUND"
if [ "$STATUS" = 404 ] && [[ "$BODY" == *'"code":"SIGNUP_NOT_FOUND"'* ]]; then
  ok "$name"
else
  bad "$name" "HTTP $STATUS, wanted 404 with '\"code\":\"SIGNUP_NOT_FOUND\"'; body: ${BODY:0:300}"
fi

# 12-14. Verify the code (ACC-04): verify_otp in Account Redis and the error format together. Only wrong codes are
#        sent, so no account is made on the cluster: one try of this sign-up used, 4 left.
# post_verify <signupId> <code>: sets STATUS and BODY for POST /v1/signups/<signupId>/verify.
post_verify() {
  STATUS="$(curl -sS -m 15 -H "X-Request-Id: $ID" -H 'Content-Type: application/json' -d "{\"code\":\"$2\"}" \
    -o "$TMP/body" -w '%{http_code}' "$BASE/v1/signups/$1/verify" 2>"$TMP/error")"
  BODY="$(cat "$TMP/body" 2>/dev/null)"
  [ -s "$TMP/error" ] && BODY="$BODY$(cat "$TMP/error")"
}

WRONG=000000
[ "${CODE:-}" = "$WRONG" ] && WRONG=111111
post_verify "${SIGNUP_ID:-none}" "$WRONG"
name="a wrong code is 400 CODE_INVALID with triesLeft 4"
if [ "$STATUS" = 400 ] && [[ "$BODY" == *'"code":"CODE_INVALID"'* && "$BODY" == *'"triesLeft":4'* ]]; then
  ok "$name"
else
  bad "$name" "HTTP $STATUS for sign-up '${SIGNUP_ID}'; body: ${BODY:0:300}"
fi

post_verify "${SIGNUP_ID:-none}" "12a456"
name="a code that is not 6 digits is 400 FIELD_INVALID on code, and uses no try"
if [ "$STATUS" = 400 ] && [[ "$BODY" == *'"code":"FIELD_INVALID"'* && "$BODY" == *'"field":"code"'* ]]; then
  ok "$name"
else
  bad "$name" "HTTP $STATUS, wanted 400 FIELD_INVALID on code; body: ${BODY:0:300}"
fi

post_verify "not-a-signup" "$WRONG"
name="verify for a sign-up id that is not a UUID is 404 SIGNUP_NOT_FOUND"
if [ "$STATUS" = 404 ] && [[ "$BODY" == *'"code":"SIGNUP_NOT_FOUND"'* ]]; then
  ok "$name"
else
  bad "$name" "HTTP $STATUS, wanted 404 with '\"code\":\"SIGNUP_NOT_FOUND\"'; body: ${BODY:0:300}"
fi

# 15-16. Login (ACC-06): the users table, Argon2id, record_failure in Account Redis and the error format together.
#        A new unknown email each run, one failure only: no real email is ever counted towards a lock.
# post_login <body>: sets STATUS and BODY for POST /v1/auth/login.
post_login() {
  STATUS="$(curl -sS -m 15 -H "X-Request-Id: $ID" -H 'Content-Type: application/json' -d "$1" -o "$TMP/body" \
    -w '%{http_code}' "$BASE/v1/auth/login" 2>"$TMP/error")"
  BODY="$(cat "$TMP/body" 2>/dev/null)"
  [ -s "$TMP/error" ] && BODY="$BODY$(cat "$TMP/error")"
}

post_login "{\"email\":\"smoke-login-${ID:0:8}@example.test\",\"password\":\"Wrong123\"}"
name="a login with an unknown email is 401 INVALID_CREDENTIALS"
if [ "$STATUS" = 401 ] && [[ "$BODY" == *'"code":"INVALID_CREDENTIALS"'* ]]; then
  ok "$name"
else
  bad "$name" "HTTP $STATUS, wanted 401 with '\"code\":\"INVALID_CREDENTIALS\"'; body: ${BODY:0:300}"
fi

post_login '{"email":"not-an-email","password":"Wrong123"}'
name="a login with an email that is not one is 400 FIELD_INVALID on email"
if [ "$STATUS" = 400 ] && [[ "$BODY" == *'"code":"FIELD_INVALID"'* && "$BODY" == *'"field":"email"'* ]]; then
  ok "$name"
else
  bad "$name" "HTTP $STATUS, wanted 400 FIELD_INVALID on email; body: ${BODY:0:300}"
fi

# 17-18. Logout (ACC-07): the caller headers, end_sessions TOKEN_OF in Account Redis and the error format together.
#        Straight to Account, so the test sends X-User-Id and X-Role as the gateway would. A new user id and a made-up
#        token: nobody's session is touched. CUSTOMER, so Video (not on kind yet) isn't asked.
# post_logout <extra curl args...>: sets STATUS and BODY for POST /v1/auth/logout.
post_logout() {
  STATUS="$(curl -sS -m 15 -H "X-Request-Id: $ID" -H 'Content-Type: application/json' "$@" -o "$TMP/body"     -w '%{http_code}' "$BASE/v1/auth/logout" 2>"$TMP/error")"
  BODY="$(cat "$TMP/body" 2>/dev/null)"
  [ -s "$TMP/error" ] && BODY="$BODY$(cat "$TMP/error")"
}

TOKEN="$(printf 'smoke%038d' 0 | tr 0 A)"   # 43 base64url characters, never issued
post_logout -d "{\"refreshToken\":\"$TOKEN\"}"
name="a logout without the gateway's headers is 401 UNAUTHENTICATED"
if [ "$STATUS" = 401 ] && [[ "$BODY" == *'"code":"UNAUTHENTICATED"'* ]]; then
  ok "$name"
else
  bad "$name" "HTTP $STATUS, wanted 401 with '\"code\":\"UNAUTHENTICATED\"'; body: ${BODY:0:300}"
fi

post_logout -H "X-User-Id: $ID" -H 'X-Role: CUSTOMER' -d "{\"refreshToken\":\"$TOKEN\"}"
name="a logout with a token that is no session is 204 (safe to repeat)"
if [ "$STATUS" = 204 ]; then
  ok "$name"
else
  bad "$name" "HTTP $STATUS, wanted 204; body: ${BODY:0:300}"
fi

# 19-20. Password reset (ACC-08): the idempotency record in PostgreSQL, the step after the reply (the users lookup,
#        start_reset in Account Redis) and resend_reset together. A new unknown email each run: a decoy reset, so no
#        email goes out and no real account is touched. Right after the start the 60 s cooldown runs: 429.
# post_json <path> <body> [extra curl args...]: sets STATUS and BODY for a POST with a JSON body.
post_json() {
  local path="$1" body="$2"
  shift 2
  STATUS="$(curl -sS -m 15 -H "X-Request-Id: $ID" -H 'Content-Type: application/json' "$@" -d "$body" \
    -o "$TMP/body" -w '%{http_code}' "$BASE$path" 2>"$TMP/error")"
  BODY="$(cat "$TMP/body" 2>/dev/null)"
  [ -s "$TMP/error" ] && BODY="$BODY$(cat "$TMP/error")"
}

RESET_KEY="$(cat /proc/sys/kernel/random/uuid 2>/dev/null || python -c 'import uuid; print(uuid.uuid4())')"
post_json /v1/password-resets "{\"email\":\"smoke-reset-${ID:0:8}@example.test\"}" -H "Idempotency-Key: $RESET_KEY"
name="a password reset for an unknown email is the same 202 ResetStarted"
RESET_ID="$(sed -n 's/.*"resetId":"\([0-9a-f-]*\)".*/\1/p' <<<"$BODY")"
if [ "$STATUS" = 202 ] && [ -n "$RESET_ID" ] && [[ "$BODY" == *'"codeExpiresInSec":'* \
    && "$BODY" == *'"resendAfterSec":'* ]]; then
  ok "$name"
else
  bad "$name" "HTTP $STATUS, wanted 202 with resetId, codeExpiresInSec and resendAfterSec; body: ${BODY:0:300}"
fi

name="its resend right away is 429 RESEND_TOO_SOON"
for _ in 1 2 3 4 5; do   # the reset is stored just after the reply: a 404 means not yet
  STATUS="$(curl -sS -m 15 -X POST -H "X-Request-Id: $ID" -o "$TMP/body" -w '%{http_code}' \
    "$BASE/v1/password-resets/${RESET_ID:-none}/resend" 2>"$TMP/error")"
  BODY="$(cat "$TMP/body" 2>/dev/null)"
  [ -s "$TMP/error" ] && BODY="$BODY$(cat "$TMP/error")"
  [ "$STATUS" = 404 ] || break
  sleep 1
done
if [ "$STATUS" = 429 ] && [[ "$BODY" == *'"code":"RESEND_TOO_SOON"'* ]]; then
  ok "$name"
else
  bad "$name" "HTTP $STATUS, wanted 429 with '\"code\":\"RESEND_TOO_SOON\"'; body: ${BODY:0:300}"
fi

# 21. Verify the reset code (ACC-09): verify_reset in Account Redis and the error format together, on the decoy of
#     check 19: no code ever matches a decoy, so the answer is always CODE_INVALID and no reset token is ever made.
post_json "/v1/password-resets/${RESET_ID:-none}/verify" '{"code":"000000"}'
name="a code for a decoy reset is 400 CODE_INVALID with the tries left"
if [ "$STATUS" = 400 ] && [[ "$BODY" == *'"code":"CODE_INVALID"'* && "$BODY" == *'"triesLeft":4'* ]]; then
  ok "$name"
else
  bad "$name" "HTTP $STATUS, wanted 400 CODE_INVALID with triesLeft 4; body: ${BODY:0:300}"
fi

# 22. Set the new password (ACC-10): take_reset_token in Account Redis and the error format together, on the decoy of
#     check 19 with a made-up token: no such token exists, so the answer is 401 and no password changes.
post_json "/v1/password-resets/${RESET_ID:-none}/complete"   '{"resetToken":"smokesmokesmokesmokesmokesmokesmokesmokesmo","newPassword":"Smoke1234","newPasswordConfirm":"Smoke1234"}'
name="a made-up reset token is 401 RESET_TOKEN_INVALID"
if [ "$STATUS" = 401 ] && [[ "$BODY" == *'"code":"RESET_TOKEN_INVALID"'* ]]; then
  ok "$name"
else
  bad "$name" "HTTP $STATUS, wanted 401 RESET_TOKEN_INVALID; body: ${BODY:0:300}"
fi

# 23. Inspect an invite link (ACC-15): the vendor_invites lookup in PostgreSQL and the error format together, with a
#     made-up token of the right shape (43 base64url characters): no link has its hash, so the answer is 404 and
#     nothing changes.
post_json "/v1/invites/inspect" '{"token":"smokesmokesmokesmokesmokesmokesmokesmokesmo"}'
name="a made-up invite token is 404 INVITE_NOT_FOUND"
if [ "$STATUS" = 404 ] && [[ "$BODY" == *'"code":"INVITE_NOT_FOUND"'* ]]; then
  ok "$name"
else
  bad "$name" "HTTP $STATUS, wanted 404 INVITE_NOT_FOUND; body: ${BODY:0:300}"
fi

# 24. The Super Admin's bootstrap Job (ACC-21): the deploy ran it, so the newest email to bootstrap.adminEmail in
#     LocalStack SES holds a link that inspects as the Super Admin's. Read-only: the link is not used. 409 INVITE_USED
#     is the same proof on a local cluster where the password was already set.
LINK="$(bash "$(dirname "$0")/../../../deploy/local/scripts/admin-invite-link.sh" 2>&1)"
post_json "/v1/invites/inspect" "{\"token\":\"${LINK##*#token=}\"}"
name="the bootstrap Job emailed the Super Admin a working set-password link"
if [ "$STATUS" = 200 ] && [[ "$BODY" == *'"role":"SUPER_ADMIN"'* ]]; then
  ok "$name"
elif [ "$STATUS" = 409 ] && [[ "$BODY" == *'"code":"INVITE_USED"'* ]]; then
  ok "$name (already used: the Super Admin has set a password)"
else
  bad "$name" "HTTP $STATUS, wanted 200 SUPER_ADMIN; link (token left out): ${LINK%%#token=*}; body: ${BODY:0:300}"
fi

[ "$FAILED" = 0 ] || { echo "$FAILED smoke check(s) failed"; exit 1; }
