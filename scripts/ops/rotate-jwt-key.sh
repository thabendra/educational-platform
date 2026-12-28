#!/usr/bin/env bash
# Rotates Account's signing key (ACC-01, §8.5) without refusing a single token. The owner runs it.
#
#   scripts/ops/rotate-jwt-key.sh <local|aws> <step>
#
#   init         aws only: the first key set into the empty secret (Terraform makes the container; locally up.sh)
#   step1        add a NEXT key (and drop the old public-only PREVIOUS)
#   step2        NEXT -> CURRENT, CURRENT -> PREVIOUS. Only when NEXT is account.jwt.publish-ahead-sec (600 s) old AND
#                every Account pod already publishes it; then it waits gateway.jwks.cache-sec (300 s) more, so every
#                gateway knows the new key before Account signs with it
#   step3        PREVIOUS loses its private key, at least 1 hour after step 2
#   --emergency  a leaked key: a set with only a new CURRENT key, at once
#   status       the keys (kids and states, never key material) and the kids each Account pod publishes
#
# Where the key set lives:
#   local  the Kubernetes Secret account-jwt-keys of namespace sparta on kind (kubectl context kind-sparta)
#   aws    the Secrets Manager secret sparta/account/jwt-keys (the aws CLI with the owner's admin role); External
#          Secrets copies it into the cluster within a minute. The pod checks of step2 and status need
#          SPARTA_KUBE_CONTEXT, the kubectl context of the EKS cluster
# The time of step 2, which step 3 waits on, is kept beside the keys: the annotation sparta.io/jwt-promoted-at
# (local) or the tag sparta:jwt-promoted-at (aws). On aws, step2 and --emergency add a row to
# docs/ops/jwt-rotation-log.md (commit it): .github/workflows/jwt-rotation-reminder.yml opens an issue when the
# last row is older than account.jwt.key-rotation-days (90).
#
# Only on kind the waits can be shortened to try the steps: SPARTA_ROTATE_PUBLISH_AHEAD_SEC, _GATEWAY_CACHE_SEC and
# _RETIRE_AFTER_SEC.
#
# The private keys go from scripts/ops/jwt-keys.py to the secret through files only this user can read, in a folder
# deleted at the end; nothing here prints them.
set -euo pipefail
export MSYS_NO_PATHCONV=1

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
KEYS="$HERE/jwt-keys.py"
LOG="${SPARTA_ROTATION_LOG:-$ROOT/docs/ops/jwt-rotation-log.md}"   # another file only in the script's tests
NAMESPACE=sparta
SECRET=account-jwt-keys
REMOTE=sparta/account/jwt-keys
ANNOTATION=sparta.io/jwt-promoted-at
TAG=sparta:jwt-promoted-at

say()  { printf '[rotate-jwt-key] %s\n' "$*"; }
fail() { printf '[rotate-jwt-key] FAILED: %s\n' "$*" >&2; exit 1; }
usage() { sed -n '4,13p' "$0" | sed 's/^# \{0,1\}//' >&2; exit 2; }

mode="${1:-}" action="${2:-}"
case "$mode" in local|aws) ;; *) usage ;; esac
case "$action" in init|step1|step2|step3|--emergency|status) ;; *) usage ;; esac
[ "$#" = 2 ] || usage

# contracts/config/config-catalogue.yaml: account.jwt.publish-ahead-sec, gateway.jwks.cache-sec; §8.5: 1 hour.
PUBLISH_AHEAD_SEC=600 GATEWAY_CACHE_SEC=300 RETIRE_AFTER_SEC=3600
if [ "$mode" = local ]; then
  PUBLISH_AHEAD_SEC="${SPARTA_ROTATE_PUBLISH_AHEAD_SEC:-$PUBLISH_AHEAD_SEC}"
  GATEWAY_CACHE_SEC="${SPARTA_ROTATE_GATEWAY_CACHE_SEC:-$GATEWAY_CACHE_SEC}"
  RETIRE_AFTER_SEC="${SPARTA_ROTATE_RETIRE_AFTER_SEC:-$RETIRE_AFTER_SEC}"
  KUBE_CONTEXT=kind-sparta
else
  KUBE_CONTEXT="${SPARTA_KUBE_CONTEXT:-}"
fi

case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) WINDOWS=1; PY=python ;; *) WINDOWS=""; PY=python3 ;; esac
native() { if [ -n "$WINDOWS" ]; then cygpath -m "$1"; else echo "$1"; fi; }   # a path Windows programs read
keys()   { "$PY" "$(native "$KEYS")" "$@"; }
kc() {
  [ -n "$KUBE_CONTEXT" ] || fail "set SPARTA_KUBE_CONTEXT to the kubectl context of the EKS cluster"
  kubectl --context "$KUBE_CONTEXT" -n "$NAMESPACE" "$@"
}
now() { date -u +%Y-%m-%dT%H:%M:%SZ; }

WORK="$(umask 077 && mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# ── The store: read and write the key set and the time of step 2. ──────────────────────────────────────────────
read_set() {   # into $WORK/keys.json
  if [ "$mode" = local ]; then
    kc get secret "$SECRET" -o jsonpath='{.data.keys\.json}' | base64 -d >"$WORK/keys.json" \
      || fail "can't read the Secret $SECRET (is kind up? deploy/local/scripts/up.sh makes it)"
  else
    aws secretsmanager get-secret-value --secret-id "$REMOTE" --query SecretString --output text >"$WORK/keys.json" \
      || fail "can't read $REMOTE from Secrets Manager"
  fi
  [ -s "$WORK/keys.json" ] || fail "the key set is empty"
}

promoted_at() {
  local value
  if [ "$mode" = local ]; then
    value="$(kc get secret "$SECRET" -o jsonpath="{.metadata.annotations.${ANNOTATION//./\\.}}")"
  else
    value="$(aws secretsmanager describe-secret --secret-id "$REMOTE" \
      --query "Tags[?Key=='$TAG'].Value | [0]" --output text)"
  fi
  [ "$value" = None ] && value=""
  echo "$value"
}

write_set() {   # write_set <file> <time of step 2 to keep, or "">
  local file="$1" promoted="$2"
  if [ "$mode" = local ]; then
    kc create secret generic "$SECRET" --from-file=keys.json="$(native "$file")" --dry-run=client -o yaml \
      | kc label --local -f - app.kubernetes.io/part-of=sparta -o yaml \
      | kc annotate --local -f - "$ANNOTATION=$promoted" -o yaml \
      | kc replace -f - >/dev/null || fail "can't write the Secret $SECRET"
  else
    aws secretsmanager put-secret-value --secret-id "$REMOTE" --secret-string "file://$(native "$file")" >/dev/null \
      || fail "can't write $REMOTE"
    if [ -n "$promoted" ]; then
      aws secretsmanager tag-resource --secret-id "$REMOTE" --tags "Key=$TAG,Value=$promoted" \
        || fail "the keys are written, but not the tag $TAG=$promoted: add it by hand, step 3 needs it"
    fi
  fi
}

log_row() {   # log_row <what> <kid>: aws only; a kind rotation is no rotation
  [ "$mode" = aws ] || return 0
  if [ ! -f "$LOG" ]; then
    mkdir -p "$(dirname "$LOG")"
    printf '# JWT signing key rotations (ACC-01)\n\n| Date (UTC) | What | CURRENT kid |\n|---|---|---|\n' >"$LOG"
  fi
  printf '| %s | %s | %s |\n' "$(now)" "$1" "$2" >>"$LOG"
  say "added a row to docs/ops/jwt-rotation-log.md: commit it (the monthly reminder reads it)"
}

kid_of() { keys show <"$WORK/keys.json" | awk -v s="$1" '$1 == s { print $2 }'; }

# ── The pods: which kids each Account pod publishes (its own JWKS, through a port-forward per pod). ──────────────
pods() {
  kc get pods -l app.kubernetes.io/name=account --field-selector=status.phase=Running \
    -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}'
}

pod_jwks() {   # pod_jwks <pod> <port>: the pod's JWKS on stdout
  local pod="$1" port="$2" forward _ body=""
  kc port-forward "pod/$pod" "$port:http" >"$WORK/forward.log" 2>&1 &
  forward=$!
  for _ in $(seq 1 20); do
    body="$(curl -s -m 3 "http://localhost:$port/.well-known/jwks.json" 2>/dev/null)" && [ -n "$body" ] && break
    sleep 1
  done
  kill "$forward" 2>/dev/null || true
  wait "$forward" 2>/dev/null || true
  [ -n "$body" ] || { cat "$WORK/forward.log" >&2; return 1; }
  echo "$body"
}

missing_on() {   # missing_on <kid>: the Running Account pods whose JWKS does not list it (none: all publish it)
  local kid="$1" pod port=18090 list
  list="$(pods)"
  [ -n "$list" ] || fail "no Running Account pod in namespace $NAMESPACE"
  for pod in $list; do
    [[ "$(pod_jwks "$pod" "$port" || true)" == *"\"kid\":\"$kid\""* ]] || echo "$pod"
    port=$((port + 1))
  done
}

# ── The steps. ──────────────────────────────────────────────────────────────────────────────────────────────────
case "$action" in
  init)
    [ "$mode" = aws ] || fail "locally deploy/local/scripts/up.sh makes the key set"
    if aws secretsmanager get-secret-value --secret-id "$REMOTE" --query SecretString --output text \
        >"$WORK/old.json" 2>/dev/null && [ -s "$WORK/old.json" ]; then
      fail "$REMOTE already holds a key set: rotate it with step1, or replace a leaked one with --emergency"
    fi
    keys init >"$WORK/new.json"
    write_set "$WORK/new.json" ""
    cp "$WORK/new.json" "$WORK/keys.json"
    log_row init "$(kid_of CURRENT)"
    say "the first key set is in $REMOTE: CURRENT $(kid_of CURRENT)"
    ;;

  step1)
    read_set
    promoted="$(promoted_at)"
    keys add-next <"$WORK/keys.json" >"$WORK/new.json" || fail "step 1 refused (above)"
    write_set "$WORK/new.json" "$promoted"
    cp "$WORK/new.json" "$WORK/keys.json"
    say "step 1 done: NEXT $(kid_of NEXT) added, CURRENT $(kid_of CURRENT) still signs"
    say "step 2 from $PUBLISH_AHEAD_SEC s on, once every Account pod publishes NEXT (each reads the file every 300 s)"
    ;;

  step2)
    read_set
    keys promote --min-next-age-sec "$PUBLISH_AHEAD_SEC" <"$WORK/keys.json" >/dev/null || fail "step 2 refused (above)"
    next="$(kid_of NEXT)"
    missing="$(missing_on "$next")"
    [ -z "$missing" ] || fail "NEXT $next is not published yet by: ${missing//$'\n'/, }. Account reads the key file every \
300 s (on aws External Secrets copies it every minute first): run step2 again in a few minutes"
    say "every Account pod publishes NEXT $next; waiting $GATEWAY_CACHE_SEC s (gateway.jwks.cache-sec) so every \
gateway's JWKS cache has it too"
    left="$GATEWAY_CACHE_SEC"
    while [ "$left" -gt 0 ]; do
      chunk=$(( left < 60 ? left : 60 )); sleep "$chunk"; left=$((left - chunk))
      [ "$left" -gt 0 ] && say "  $left s more"
    done
    read_set   # again: nothing may have changed meanwhile
    [ "$(kid_of NEXT)" = "$next" ] || fail "the key set changed while waiting: run step2 again"
    keys promote --min-next-age-sec "$PUBLISH_AHEAD_SEC" <"$WORK/keys.json" >"$WORK/new.json" \
      || fail "step 2 refused (above)"
    write_set "$WORK/new.json" "$(now)"
    cp "$WORK/new.json" "$WORK/keys.json"
    log_row "step 2" "$next"
    say "step 2 done: CURRENT $next, PREVIOUS $(kid_of PREVIOUS) (still published). Account signs with $next from its \
next refresh (<= 300 s); 'status' shows each pod's key. Step 3 from $RETIRE_AFTER_SEC s on"
    ;;

  step3)
    read_set
    promoted="$(promoted_at)"
    [ -n "$promoted" ] || fail "no time of step 2 ($ANNOTATION / $TAG): was step 2 run with this script?"
    keys retire --promoted-at "$promoted" --min-wait-sec "$RETIRE_AFTER_SEC" <"$WORK/keys.json" >"$WORK/new.json" \
      || fail "step 3 refused (above)"
    write_set "$WORK/new.json" "$promoted"
    cp "$WORK/new.json" "$WORK/keys.json"
    say "step 3 done: PREVIOUS $(kid_of PREVIOUS) can no longer sign; it stays published until the next step 1"
    ;;

  --emergency)
    keys emergency >"$WORK/new.json"
    write_set "$WORK/new.json" ""
    cp "$WORK/new.json" "$WORK/keys.json"
    log_row emergency "$(kid_of CURRENT)"
    say "emergency done: only CURRENT $(kid_of CURRENT) is left. From each pod's next refresh (<= 300 s) Account signs \
with it, and tokens of the removed keys fail within their 60 s plus the gateway's cache (300 s). Sessions stay: \
the next refresh gives new tokens"
    ;;

  status)
    read_set
    say "key set:"
    keys show <"$WORK/keys.json" | sed 's/^/  /'
    promoted="$(promoted_at)"
    [ -z "$promoted" ] || say "step 2 was at $promoted"
    port=18090
    for pod in $(pods); do
      published="$(pod_jwks "$pod" "$port" | grep -o '"kid":"[^"]*"' | cut -d'"' -f4 | tr '\n' ' ' || true)"
      signing="$(kc logs "pod/$pod" -c account 2>/dev/null | grep '"keys.loaded"' | tail -1 \
        | grep -o '"currentKid":"[^"]*"' | cut -d'"' -f4 || true)"
      say "pod $pod publishes: ${published:-?} signs with: ${signing:-?}"
      port=$((port + 1))
    done
    ;;
esac
