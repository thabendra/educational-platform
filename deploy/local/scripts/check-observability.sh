#!/usr/bin/env bash
# PLT-08 end to end on kind: telemetry from a real service through the real collector into Tempo and Loki.
# Needs: up.sh --with observability, and deploy.sh hello.
#
#   deploy/local/scripts/check-observability.sh
#
# Checks: one request found by its X-Request-Id in Tempo, with the same request_id and trace_id in Loki (AC-1 for one
# service; INT-01 extends it across gateway, GraphQL, Video and Notification, and adds AC-8); a password field is ***
# and a JWT and an email in free text are [REDACTED] in Loki (AC-2, AC-3); no spans for /actuator (AC-9); with the
# collector stopped, 100 requests all succeed in normal time (AC-7).
. "$(dirname "$0")/lib.sh"
load_versions

cluster_exists || fail "the cluster is not running; run deploy/local/scripts/up.sh --with observability"
k -n platform get svc tempo loki >/dev/null 2>&1 || fail "no Grafana stack; run up.sh --with observability"
k -n sparta get deploy hello >/dev/null 2>&1 || fail "hello is not deployed; run deploy/local/scripts/deploy.sh hello"

HELLO="http://localhost:8080/hello"
TEMPO="/api/v1/namespaces/platform/services/tempo:3200/proxy"
LOKI="/api/v1/namespaces/platform/services/loki:3100/proxy"
FAILED=0

ok()  { printf '[%s] %-58s OK\n' "$SCRIPT_NAME" "$1"; }
bad() { printf '[%s] %-58s FAILED  %s\n' "$SCRIPT_NAME" "$1" "$2" >&2; FAILED=1; }
raw() { k get --raw "$1" 2>/dev/null || true; }
urlencode() { local s="$1" out="" c i; for ((i = 0; i < ${#s}; i++)); do c="${s:i:1}"
  case "$c" in [A-Za-z0-9._~-]) out+="$c" ;; *) out+="$(printf '%%%02X' "'$c")" ;; esac; done; echo "$out"; }
new_id() { printf '0190%04x-%04x-7%03x-8%03x-%012x\n' $RANDOM $RANDOM $((RANDOM % 4096)) $((RANDOM % 4096)) \
  $(( (RANDOM << 30) | (RANDOM << 15) | RANDOM )); }
# until <seconds> <command...>: retry until the command prints something (telemetry arrives in batches).
until_found() { local end=$((SECONDS + $1)) out; shift
  while [ $SECONDS -lt $end ]; do out="$("$@")"; [ -n "$out" ] && { echo "$out"; return 0; }; sleep 3; done; return 1; }
loki_lines() { raw "$LOKI/loki/api/v1/query_range?limit=20&since=15m&query=$(urlencode "$1")" | grep -o '"values":\[\[.*' || true; }

# ── AC-1 (one service): find a request by its X-Request-Id in Tempo, and its log lines in Loki ─────────────
RID="$(new_id)"
curl -s -o /dev/null -H "X-Request-Id: $RID" "$HELLO/fail" || true      # a 500 writes a request.failed line
tempo_trace() { raw "$TEMPO/api/search?limit=5&q=$(urlencode "{ span.sparta.request_id = \"$RID\" }")" \
  | grep -o '"traceID":"[0-9a-f]*"' | head -1 | cut -d'"' -f4 || true; }
if TRACE="$(until_found 60 tempo_trace)"; then ok "Tempo: trace found by sparta.request_id"; else bad "Tempo: trace by sparta.request_id" "none in 60 s"; TRACE=""; fi
loki_request() { raw "$LOKI/loki/api/v1/query_range?limit=5&since=15m&query=$(urlencode "{service_name=\"hello\"} | request_id=\"$RID\"")" \
  | grep -o '"trace_id":"[0-9a-f]*"' | head -1 | cut -d'"' -f4 || true; }
if LOG_TRACE="$(until_found 60 loki_request)"; then
  if [ -z "$TRACE" ] || [ "$LOG_TRACE" = "$TRACE" ]; then ok "Loki: log line with the same request_id and trace_id"
  else bad "Loki: same trace_id as Tempo" "log $LOG_TRACE, trace $TRACE"; fi
else bad "Loki: log line by request_id" "none in 60 s"; fi

# ── AC-2, AC-3: a record with a secret field and secrets in free text, through the collector ──────────────
MARK="check-$(new_id)"
JWT="eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.c2lnbmF0dXJl"
RECORD="{\"resourceLogs\":[{\"resource\":{\"attributes\":[{\"key\":\"service.name\",\"value\":{\"stringValue\":\"check-observability\"}}]},\"scopeLogs\":[{\"logRecords\":[{\"body\":{\"stringValue\":\"$MARK token $JWT for ann@example.org\"},\"attributes\":[{\"key\":\"password\",\"value\":{\"stringValue\":\"Secret123\"}}]}]}]}]}"
# From inside the cluster: the collector listens on its pod IP, so a port-forward (pod localhost) cannot reach it.
k -n platform run "check-otlp-$RANDOM" --rm -i --quiet --restart=Never --image="$BUSYBOX_IMAGE" --   wget -q -O /dev/null --header 'Content-Type: application/json' --post-data "$RECORD"   http://otel-collector.platform:4318/v1/logs >/dev/null 2>&1 || bad "AC-2/AC-3: send a record to the collector" "wget failed"
if LINE="$(until_found 60 loki_lines "{service_name=\"check-observability\"} |= \"$MARK\"")"; then
  case "$LINE" in *Secret123*) bad "AC-2: password is *** in Loki" "the value is still there" ;; *) ok "AC-2: password is *** in Loki" ;; esac
  case "$LINE" in *"$JWT"*|*ann@example.org*) bad "AC-3: JWT and email are [REDACTED] in Loki" "still there" ;;
    *REDACTED*) ok "AC-3: JWT and email are [REDACTED] in Loki" ;; *) bad "AC-3: [REDACTED] in Loki" "no marker in: ${LINE:0:200}" ;; esac
else bad "AC-2/AC-3: the test record in Loki" "none in 60 s"; fi

# ── AC-9: the probes run every few seconds, yet Tempo has no /actuator spans ─────────────────────────────
ACT="$(raw "$TEMPO/api/search?limit=5&start=$(( $(date +%s) - 900 ))&end=$(date +%s)&q=$(urlencode '{ span.url.path =~ "/actuator.*" }')" \
  | grep -o '"traceID"' | head -1 || true)"
[ -z "$ACT" ] && ok "AC-9: no /actuator spans in the last 15 minutes" || bad "AC-9: no /actuator spans" "Tempo has some"

# ── AC-7: with the collector stopped, 100 requests all succeed in normal time ────────────────────────────
timed_requests() {   # prints: <failures> <average ms>
  local fails=0 total=0 t code
  for _ in $(seq 1 100); do
    read -r code t < <(curl -s -o /dev/null -w '%{http_code} %{time_total}\n' "$HELLO")
    [ "$code" = 200 ] || fails=$((fails + 1))
    total=$(awk -v a="$total" -v b="$t" 'BEGIN { print a + b }')
  done
  echo "$fails $(awk -v t="$total" 'BEGIN { printf "%d", t * 10 }')"   # total s / 100 * 1000 = ms average
}
read -r _ BEFORE < <(timed_requests)
k -n platform scale deploy/otel-collector --replicas=0 >/dev/null
k -n platform wait --for=delete pod -l app.kubernetes.io/name=opentelemetry-collector --timeout=60s >/dev/null 2>&1 || true
read -r FAILS DURING < <(timed_requests)
k -n platform scale deploy/otel-collector --replicas=1 >/dev/null
k -n platform rollout status deploy/otel-collector --timeout=120s >/dev/null
if [ "$FAILS" -eq 0 ] && [ "$DURING" -le $((BEFORE * 2 + 50)) ]; then
  ok "AC-7: collector down, 100/100 OK (avg ${DURING} ms, before ${BEFORE} ms)"
else
  bad "AC-7: collector down, 100 requests" "$FAILS failed, avg ${DURING} ms (before ${BEFORE} ms)"
fi

[ "$FAILED" -eq 0 ] || fail "some observability checks failed"
say "All PLT-08 checks passed."
