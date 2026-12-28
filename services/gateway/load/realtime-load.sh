#!/usr/bin/env bash
# GW-04's load tests on kind (AC-7 and AC-8); run by hand, never by CI. Needs the kind cluster with the gateway
# (deploy/local/scripts/deploy.sh gateway), kubectl on it, and Node 22+.
#
#   services/gateway/load/realtime-load.sh restart   AC-7: 200 sockets, the gateway restarted: 1001 and back in 30 s
#   services/gateway/load/realtime-load.sh idle      AC-8: 5,000 idle sockets for 10 minutes: no error, memory in limit
#   … [--sockets N] [--minutes M] [--base ws://localhost:8080]   (passed to realtime-load.mjs)
#
# Chat isn't built yet, so for the test the echo server of echo.mjs stands in for it: the Deployment and Service
# "chat" (echo-chat.yaml), behind the same route, mesh and network rules. All sockets come from this machine, one IP,
# so the gateway's per-IP limit of public routes (60 a minute, GW-03) is raised during the test. On exit, also after a
# failure or Ctrl-C, the echo Chat is deleted and the limit is back to the chart's.
set -euo pipefail
MODE="${1:?usage: realtime-load.sh restart|idle [--sockets N] [--minutes M] [--base ws://host:port]}"
shift
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
LIMIT_VAR=SPARTA_GATEWAY_RATE_LIMIT_PER_IP_PUBLIC_PER_MIN
k() { kubectl -n sparta "$@"; }

# Never replace a real Chat: only an echo Chat (labelled by this script) may be there already.
if k get deploy chat >/dev/null 2>&1 \
  && [ "$(k get deploy chat -o jsonpath='{.metadata.labels.sparta\.io/load-test}')" != echo ]; then
  echo "a real chat Deployment runs in the sparta namespace: this test would replace it. Stopping." >&2
  exit 2
fi
k get deploy gateway >/dev/null || { echo "no gateway in the sparta namespace: deploy it first" >&2; exit 2; }

cleanup() {
  echo "cleanup: the echo Chat goes, the gateway's per-IP limit is the chart's again"
  k delete deploy,service,configmap -l sparta.io/load-test=echo --ignore-not-found --wait=false || true
  k set env deploy/gateway "$LIMIT_VAR-" >/dev/null || true
  k rollout status deploy/gateway --timeout=300s >/dev/null || true
}
trap cleanup EXIT

echo "the echo Chat (node:24-alpine, echo.mjs)"
k create configmap chat-echo --from-file=echo.mjs="$HERE/echo.mjs" --dry-run=client -o yaml \
  | kubectl label --local -f - sparta.io/load-test=echo -o yaml | k apply -f -
k apply -f "$HERE/echo-chat.yaml"
k rollout status deploy/chat --timeout=180s

echo "the gateway's per-IP limit of public routes raised for the test"
k set env deploy/gateway "$LIMIT_VAR=1000000"
k rollout status deploy/gateway --timeout=300s

restarts() {
  k get pod -l app.kubernetes.io/name=gateway \
    -o jsonpath='{range .items[*]}{range .status.containerStatuses[*]}{.restartCount}{"\n"}{end}{end}' \
    | awk '{n += $1} END {print n + 0}'
}
before="$(restarts)"

result=0
node "$HERE/realtime-load.mjs" "$MODE" "$@" || result=$?

if [ "$MODE" = idle ]; then
  # Without metrics-server there is no kubectl top: a pod past its memory limit is OOMKilled and restarted instead.
  oom="$(k get pod -l app.kubernetes.io/name=gateway \
    -o jsonpath='{range .items[*]}{range .status.containerStatuses[*]}{.lastState.terminated.reason}{"\n"}{end}{end}' \
    | grep -c OOMKilled || true)"
  if [ "$(restarts)" = "$before" ] && [ "$oom" = 0 ]; then
    echo "✅ no gateway container restarted or was OOMKilled during the test"
  else
    echo "❌ gateway containers restarted during the test (OOMKilled: $oom)"
    result=1
  fi
fi
exit "$result"
