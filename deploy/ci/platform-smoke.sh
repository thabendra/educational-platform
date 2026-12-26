#!/usr/bin/env bash
# The platform smoke on kind (PLT-11): the cluster platform working, not only rendered (infra.yml checks that).
# CI (.github/workflows/platform-smoke.yml) runs it on a fresh cluster after
#   deploy/local/scripts/up.sh --with linkerd            its output saved for --install-log (AC-1)
#   deploy/local/scripts/deploy.sh hello --set replicas=2
#   deploy/local/scripts/deploy.sh gateway --set replicas=2
#
#   deploy/ci/platform-smoke.sh [--install-log <file with up.sh's output>] [--only "AC-3 AC-2 ..."]
#
#   AC-1   install.sh finished within 8 minutes and every Deployment in platform is Available
#   AC-12  hello's Flyway Job, meshed (the proxy is a native sidecar), reached Complete
#   AC-5   Pod Security restricted in sparta: a root Pod is refused; a root Deployment is warned and gets no pod
#   AC-3   smoke-caller calls smoke-grpc's port grpc; the same pod with service account hello gets PERMISSION_DENIED
#   AC-2   smoke-grpc's proxy saw smoke-caller's calls over mTLS (tls="true" with its mesh identity)
#   AC-4   a pod in namespace default can't connect to hello; a pod in platform reaches hello's management port
#   AC-6   draining the node of one hello pod keeps at least 1 Ready; the second comes back on the other node
#   AC-7   100 requests/s to hello's Service from a pod in the cluster while hello moves to a new digest: none fails
#   AC-10  (GW-01) 100 requests/s through ingress-nginx and the gateway while the gateway moves to a new digest
#   CON-02 GET /hello/grpc: hello calls its own HelloService through GrpcClients and the mesh; R logged on both sides
#   PLT-09 AC-12: a chart whose readiness probe fails is rolled back by Helm itself; hello keeps running and answering
#
# Since GW-01 the gateway is the only public entry (A-20): hello has no Ingress. Its single calls go through kubectl
# port-forward (hello_forward), its load from a pod in the cluster (k6_pod).
#
# Every check runs even after one fails; the script exits 1 if any failed. The smoke objects (label sparta.io/smoke)
# go at the end and a drained node is uncordoned, so it can run on a laptop's cluster too. The smoke pods' calls
# come from deploy/ci/smoke/allowed-calls.yaml through the same generator as the real table.
. "$(dirname "$0")/../local/scripts/lib.sh"

INSTALL_LOG=""
ONLY=""   # empty: every check; else only these (setup runs whenever AC-2 or AC-3 does)
while [ $# -gt 0 ]; do
  case "$1" in
    --install-log) [ $# -ge 2 ] || fail "--install-log needs a file"; INSTALL_LOG="$2"; shift 2 ;;
    --only) [ $# -ge 2 ] || fail "--only needs check names, e.g. \"AC-3 AC-2\""; ONLY="$2"; shift 2 ;;
    -h|--help) sed -n '2,22p' "$0"; exit 0 ;;
    *) fail "unknown option $1 (see --help)" ;;
  esac
done

guard_aws
load_versions
cluster_exists || fail "the kind cluster is not running (deploy/local/scripts/up.sh --with linkerd)"
SMOKE_DIR="$ROOT/deploy/ci/smoke"
WORK="$(mktemp -d)"
# Git Bash: a C:/... path, which kubectl and python (Windows programs, no path conversion here) understand.
command -v cygpath >/dev/null && WORK="$(cygpath -m "$WORK")"
PY=""
for py in python3 python; do   # the first one with PyYAML (the allowed-calls generator needs it)
  command -v "$py" >/dev/null && "$py" -c "import yaml" 2>/dev/null && { PY="$py"; break; }
done
[ -n "$PY" ] || fail "python3 with PyYAML is needed (python3 -m pip install pyyaml==6.0.3)"
MESH_ID="serviceaccount.identity.linkerd.cluster.local"

cleanup() {
  local node
  [ -f "$WORK/drained" ] && for node in $(cat "$WORK/drained"); do k uncordon "$node" >/dev/null 2>&1 || true; done
  [ -n "${HELLO_PF:-}" ] && kill "$HELLO_PF" 2>/dev/null
  k delete pods,configmaps,deployments,services,serviceaccounts,networkpolicies,servers.policy.linkerd.io,authorizationpolicies.policy.linkerd.io,meshtlsauthentications.policy.linkerd.io \
    -A -l sparta.io/smoke=true --ignore-not-found --wait=false >/dev/null 2>&1 || true
  rm -rf "$WORK"
}
trap cleanup EXIT

# ── Results. ──────────────────────────────────────────────────────────────────────────────────────────────────
FAILED=0
ROWS=""
# check <AC> <title> <function>: runs it with its output kept; 0 passed, $SKIP skipped, anything else failed.
check() {
  local ac="$1" title="$2" start=$SECONDS out rc=0 mark
  shift 2
  if [ -n "$ONLY" ]; then
    local wanted=" $ONLY "
    case "$wanted" in *" AC-2 "*|*" AC-3 "*) wanted="$wanted setup " ;; esac
    case "$wanted" in *" $ac "*) ;; *) return 0 ;; esac
  fi
  out="$("$@" 2>&1)" || rc=$?
  case $rc in
    0) mark="✅" ;;
    "$SKIP") mark="⏭️" ;;
    *) mark="❌"; FAILED=$((FAILED + 1)) ;;
  esac
  printf '%s %-6s %s (%ss)\n' "$mark" "$ac" "$title" "$((SECONDS - start))"
  [ -n "$out" ] && printf '%s\n' "$out" | sed 's/^/         /'
  ROWS="$ROWS| $ac | $title | $mark | $((SECONDS - start)) s |\n"
}

# ── Helpers. ──────────────────────────────────────────────────────────────────────────────────────────────────
pod_security() {   # the restricted container rules, for the smoke pods
  cat <<EOF
  securityContext:
    runAsNonRoot: true
    runAsUser: ${1:-65532}
    runAsGroup: ${1:-65532}
    seccompProfile: {type: RuntimeDefault}
EOF
}
container_security() {
  cat <<EOF
      securityContext: {allowPrivilegeEscalation: false, readOnlyRootFilesystem: true, capabilities: {drop: [ALL]}}
      resources: {requests: {cpu: 10m, memory: 16Mi}, limits: {memory: 64Mi}}
EOF
}

# run_pod <namespace> <name> <service account> <label name> <image> <arg>...: a one-shot pod; waits for its end and
# sets POD_EXIT (the container's exit code) and POD_LOG.
run_pod() {
  local ns="$1" name="$2" sa="$3" label="$4" image="$5" arg args="" i phase
  shift 5
  for arg in "$@"; do args="$args\"$arg\", "; done
  k -n "$ns" delete pod "$name" --ignore-not-found --wait >/dev/null 2>&1
  {
    cat <<EOF
apiVersion: v1
kind: Pod
metadata:
  name: $name
  namespace: $ns
  labels: {app.kubernetes.io/name: $label, sparta.io/smoke: "true"}
spec:
  restartPolicy: Never
  automountServiceAccountToken: false
EOF
    [ -n "$sa" ] && echo "  serviceAccountName: $sa"
    pod_security
    cat <<EOF
  containers:
    - name: main
      image: $image
      args: [${args%, }]
EOF
    container_security
  } | k apply -f - >/dev/null || { POD_EXIT=255; POD_LOG="could not create pod $ns/$name"; return 0; }
  phase=""
  for i in $(seq 1 90); do
    phase="$(k -n "$ns" get pod "$name" -o jsonpath='{.status.phase}' 2>/dev/null)"
    case "$phase" in Succeeded|Failed) break ;; esac
    sleep 2
  done
  POD_EXIT="$(k -n "$ns" get pod "$name" -o jsonpath='{.status.containerStatuses[?(@.name=="main")].state.terminated.exitCode}' 2>/dev/null)"
  POD_LOG="$(k -n "$ns" logs "$name" -c main 2>&1 | tail -n 5)"
  [ -n "$POD_EXIT" ] || { POD_EXIT=255; POD_LOG="pod $ns/$name did not finish (phase ${phase:-unknown}) $POD_LOG"; }
}

# hello_pods: "<pod> <node> <Ready>" for each hello pod that isn't terminating.
hello_pods() {
  k -n sparta get pods -l app.kubernetes.io/name=hello -o go-template='{{range .items}}{{if not .metadata.deletionTimestamp}}{{.metadata.name}} {{.spec.nodeName}} {{range .status.conditions}}{{if eq .type "Ready"}}{{.status}}{{end}}{{end}}{{"\n"}}{{end}}{{end}}'
}
hello_ready() { hello_pods | awk '$3 == "True"' | wc -l | tr -d ' '; }

# hello_forward: kubectl port-forward to hello's Service (no Ingress since GW-01), as deploy/ci/service-smoke.sh does;
# sets HELLO_URL. hello_forward_stop ends it (cleanup does too).
HELLO_PORT=18080
HELLO_PF=""
hello_forward() {
  local i
  k -n sparta port-forward svc/hello "$HELLO_PORT:http" >/dev/null 2>&1 &
  HELLO_PF=$!
  HELLO_URL="http://localhost:$HELLO_PORT"
  for i in $(seq 1 30); do
    curl -s -o /dev/null "$HELLO_URL/hello" && return 0   # any HTTP answer: the forward is up
    sleep 1
  done
  hello_forward_stop
  echo "the port-forward to hello's Service did not start"
  return 1
}
hello_forward_stop() { [ -n "$HELLO_PF" ] && { kill "$HELLO_PF" 2>/dev/null; wait "$HELLO_PF" 2>/dev/null; }; HELLO_PF=""; }

# new_digest <service>: the image it runs again with one label more, pushed: a new digest, as a real release has
# (the same code). Sets NEW_DIGEST.
NEW_DIGEST=""
new_digest() {
  local service="$1" repo="localhost:5001/$1" current
  current="$(k -n sparta get deployment "$service" -o jsonpath="{.spec.template.spec.containers[?(@.name==\"$service\")].image}")"
  case "$current" in "$repo@sha256:"*) ;; *) echo "$service runs '$current', not an image of $repo"; return 1 ;; esac
  docker pull -q "$current" >/dev/null || { echo "could not pull $current"; return 1; }
  printf 'FROM %s\nLABEL io.sparta.smoke.upgrade="%s"\n' "$current" "$(date +%s)" \
    | docker build -q -t "$repo:smoke-upgrade" - >/dev/null || return 1
  docker push -q "$repo:smoke-upgrade" >/dev/null || return 1
  NEW_DIGEST="$(docker inspect --format '{{range .RepoDigests}}{{println .}}{{end}}' "$repo:smoke-upgrade" | grep "^$repo@" | head -n 1 | cut -d@ -f2)"
  [ -n "$NEW_DIGEST" ] && [ "$repo@$NEW_DIGEST" != "$current" ] || { echo "no new digest"; return 1; }
  echo "upgrade $service ${current#*@} -> $NEW_DIGEST"
}

# k6_pod <target> <duration>: deploy/ci/smoke/k6.js in a pod in the cluster, against hello's Service. hello's HTTP port
# takes only "outside" callers (deploy/platform/allowed-calls.yaml): locally an unmeshed pod in namespace platform
# with ingress-nginx's name label, which is what this pod is, so no policy changes for the smoke. Its other labels
# keep it out of ingress-nginx's Service. k6_pod_wait waits for its end: k6's exit code, the log in $WORK/k6.log.
k6_pod() {
  local target="$1" duration="$2" script="$SMOKE_DIR/k6.js" i
  command -v cygpath >/dev/null && script="$(cygpath -m "$script")"
  k -n platform delete pod smoke-k6 --ignore-not-found --wait >/dev/null 2>&1
  k -n platform delete configmap smoke-k6 --ignore-not-found >/dev/null 2>&1
  k -n platform create configmap smoke-k6 --from-file=k6.js="$script" >/dev/null || return 1
  k -n platform label configmap smoke-k6 sparta.io/smoke=true >/dev/null || return 1
  k apply -f - >/dev/null <<EOF || return 1
apiVersion: v1
kind: Pod
metadata:
  name: smoke-k6
  namespace: platform
  labels: {app.kubernetes.io/name: ingress-nginx, app.kubernetes.io/component: smoke-load, sparta.io/smoke: "true"}
  annotations: {linkerd.io/inject: disabled}
spec:
  restartPolicy: Never
  automountServiceAccountToken: false
$(pod_security 12345)
  containers:
    - name: main
      image: $K6_IMAGE
      args: [run, --quiet, -e, "TARGET=$target", -e, "DURATION=$duration", -e, NEW_CONNECTIONS=1, /smoke/k6.js]
      volumeMounts: [{name: script, mountPath: /smoke, readOnly: true}, {name: tmp, mountPath: /tmp}]
      securityContext: {allowPrivilegeEscalation: false, readOnlyRootFilesystem: true, capabilities: {drop: [ALL]}}
      resources: {requests: {cpu: 200m, memory: 64Mi}, limits: {memory: 256Mi}}
  volumes:
    - {name: script, configMap: {name: smoke-k6}}
    - {name: tmp, emptyDir: {}}
EOF
  for i in $(seq 1 60); do
    [ "$(k -n platform get pod smoke-k6 -o jsonpath='{.status.phase}' 2>/dev/null)" = Running ] && return 0
    sleep 2
  done
  echo "the k6 pod did not start: $(k -n platform get pod smoke-k6 --no-headers 2>&1)"
  return 1
}
k6_pod_wait() {
  local i phase code
  for i in $(seq 1 300); do   # the load's duration is at most 300 s, then k6 writes its summary
    phase="$(k -n platform get pod smoke-k6 -o jsonpath='{.status.phase}' 2>/dev/null)"
    case "$phase" in Succeeded|Failed) break ;; esac
    sleep 2
  done
  k -n platform logs smoke-k6 -c main >"$WORK/k6.log" 2>&1
  code="$(k -n platform get pod smoke-k6 -o jsonpath='{.status.containerStatuses[?(@.name=="main")].state.terminated.exitCode}' 2>/dev/null)"
  return "${code:-255}"
}
k6_pod_stop() { k -n platform delete pod smoke-k6 --ignore-not-found --wait=false >/dev/null 2>&1; }

# upgrade_under_load <service> <wait> <stop>: with the load running (started by the caller), helm upgrades <service>
# to NEW_DIGEST; <wait> waits for the load (k6's exit code, its log in $WORK/k6.log), <stop> ends it early. Passes when
# the rollout ended before the load did, no request failed, and the new digest runs.
upgrade_under_load() {
  local service="$1" wait="$2" stop="$3" upgraded_at k6_rc=0 k6_done_at
  sleep 15   # steady load first; the rollout must end within the load's 300 s
  h upgrade "$service" "$ROOT/services/$service/chart" -n sparta --reuse-values --set image.digest="$NEW_DIGEST" \
    --wait --timeout 10m >/dev/null || { echo "helm upgrade failed"; "$stop"; return 1; }
  upgraded_at=$SECONDS
  "$wait" || k6_rc=$?
  k6_done_at=$SECONDS
  grep -E 'http_reqs|http_req_failed|checks|dropped_iterations|thresholds' "$WORK/k6.log" | sed 's/^ *//' | head -n 8
  echo "rollout finished $((k6_done_at - upgraded_at))s before the load ended"
  [ $((k6_done_at - upgraded_at)) -gt 0 ] || { echo "the rollout outlasted the load"; return 1; }
  [ "$k6_rc" = 0 ] || { echo "k6 exit $k6_rc: a request failed"; tail -n 20 "$WORK/k6.log"; return 1; }
  [ "$(k -n sparta get deployment "$service" -o jsonpath="{.spec.template.spec.containers[?(@.name==\"$service\")].image}")" \
    = "localhost:5001/$service@$NEW_DIGEST" ] || { echo "$service does not run the new digest"; return 1; }
}

# ── AC-1. ─────────────────────────────────────────────────────────────────────────────────────────────────────
ac1_install() {
  [ -n "$INSTALL_LOG" ] || { echo "no --install-log given (CI passes up.sh's output on a fresh cluster)"; return $SKIP; }
  local secs
  secs="$(sed -n 's/.*Platform installed in \([0-9]*\)s.*/\1/p' "$INSTALL_LOG" | tail -n 1)"
  [ -n "$secs" ] || { echo "no 'Platform installed in' line in $INSTALL_LOG"; return 1; }
  echo "install.sh local --with linkerd took ${secs}s (at most 480s)"
  k -n platform wait --for=condition=Available deployment --all --timeout=2m >/dev/null \
    || { k -n platform get deployments; return 1; }
  echo "every Deployment in platform is Available"
  [ "$secs" -le 480 ]
}

# ── AC-12. ────────────────────────────────────────────────────────────────────────────────────────────────────
ac12_migration() {
  # Helm deletes the hook Job once it succeeds; its Completed event stays (an hour on kind).
  local events
  events="$(k -n sparta get events --field-selector involvedObject.kind=Job,involvedObject.name=hello-migrate,reason=Completed \
            -o jsonpath='{range .items[*]}{.lastTimestamp} {.message}{"\n"}{end}' 2>/dev/null)"
  [ -n "$events" ] || { echo "no Completed event for Job hello-migrate (deploy.sh hello in the last hour?)"; return 1; }
  echo "Job hello-migrate: $(printf '%s\n' "$events" | tail -n 1)"
  [ "$(k get namespace sparta -o jsonpath='{.metadata.annotations.linkerd\.io/inject}')" = enabled ] \
    || { echo "namespace sparta is not meshed"; return 1; }
  echo "namespace sparta injects the proxy into every pod, the Job's included; Helm waited for it to complete"
  h -n sparta status hello -o json | grep -q '"status":"deployed"' || { echo "release hello is not deployed"; return 1; }
}

# ── AC-5. ─────────────────────────────────────────────────────────────────────────────────────────────────────
root_spec() {
  cat <<EOF
      securityContext: {runAsUser: 0}
      containers:
        - name: main
          image: $BUSYBOX_IMAGE
          command: [sleep, "3600"]
EOF
}
ac5_pod_security() {
  local out i
  out="$({ printf 'apiVersion: v1\nkind: Pod\nmetadata: {name: smoke-root, namespace: sparta, labels: {sparta.io/smoke: "true"}}\nspec:\n'
           root_spec | sed 's/^    //'; } | k apply --dry-run=server -f - 2>&1)" \
    && { echo "a root Pod was accepted: $out"; return 1; }
  printf '%s\n' "$out" | grep -q 'violates PodSecurity "restricted' || { echo "unexpected: $out"; return 1; }
  echo "root Pod refused: $(printf '%s\n' "$out" | grep -o 'violates PodSecurity "restricted[^:]*')"

  out="$({ cat <<EOF
apiVersion: apps/v1
kind: Deployment
metadata: {name: smoke-root, namespace: sparta, labels: {sparta.io/smoke: "true"}}
spec:
  replicas: 1
  selector: {matchLabels: {app.kubernetes.io/name: smoke-root}}
  template:
    metadata: {labels: {app.kubernetes.io/name: smoke-root, sparta.io/smoke: "true"}}
    spec:
EOF
           root_spec; } | k apply -f - 2>&1)" || { echo "the root Deployment could not be stored: $out"; return 1; }
  printf '%s\n' "$out" | grep -q 'would violate PodSecurity "restricted' || { echo "no Pod Security warning: $out"; return 1; }
  echo "root Deployment stored with the warning 'would violate PodSecurity \"restricted\"'"
  for i in $(seq 1 30); do
    out="$(k -n sparta get events --field-selector reason=FailedCreate -o jsonpath='{range .items[*]}{.involvedObject.name} {.message}{"\n"}{end}' | grep '^smoke-root-' | tail -n 1)"
    [ -n "$out" ] && break
    sleep 2
  done
  k -n sparta delete deployment smoke-root --wait=false >/dev/null
  [ -n "$out" ] || { echo "no FailedCreate event for its ReplicaSet"; return 1; }
  printf '%s\n' "$out" | grep -q 'violates PodSecurity' || { echo "FailedCreate for another reason: $out"; return 1; }
  echo "its ReplicaSet can't create the pod: FailedCreate, violates PodSecurity"
  [ -z "$(k -n sparta get pods -l app.kubernetes.io/name=smoke-root -o name)" ] || { echo "a root pod exists"; return 1; }
}

# ── The smoke target and its policies (no check of its own). ────────────────────────────────────────────────
smoke_setup() {
  "$PY" "$ROOT/deploy/platform/generate-policies.py" --table "$SMOKE_DIR/allowed-calls.yaml" --out "$WORK/{env}.yaml" >/dev/null \
    || { echo "the generator refused deploy/ci/smoke/allowed-calls.yaml"; return 1; }
  # The rows' own objects only (default-deny-ingress and platform-ports are the real table's), labelled for cleanup.
  "$PY" - "$WORK/local.yaml" >"$WORK/smoke-policies.yaml" <<'PY' || return 1
import sys, yaml
docs = [d for d in yaml.safe_load_all(open(sys.argv[1], encoding="utf-8")) if d]
keep = [d for d in docs if d["metadata"]["name"] not in ("default-deny-ingress", "platform-ports")]
for d in keep:
    d["metadata"]["labels"]["sparta.io/smoke"] = "true"
print(yaml.safe_dump_all(keep, sort_keys=False), end="")
PY
  sed "s|\${AGNHOST_IMAGE}|$AGNHOST_IMAGE|g" "$SMOKE_DIR/smoke-grpc.yaml" | k apply -f - >/dev/null || return 1
  k apply -f "$WORK/smoke-policies.yaml" >/dev/null || return 1
  k -n sparta rollout status deployment/smoke-grpc --timeout=3m >/dev/null || { k -n sparta get pods -l app.kubernetes.io/name=smoke-grpc; return 1; }
  echo "smoke-grpc Ready; $(grep -c '^kind:' "$WORK/smoke-policies.yaml") policy objects from deploy/ci/smoke/allowed-calls.yaml"
}

# ── AC-3. ─────────────────────────────────────────────────────────────────────────────────────────────────────
probe() { run_pod sparta "$1" "$2" smoke-caller "$GRPC_HEALTH_PROBE_IMAGE" -addr=smoke-grpc:9090 -connect-timeout=10s -rpc-timeout=10s; }
ac3_mesh_policy() {
  local ok=0
  probe smoke-call-listed smoke-caller
  if [ "$POD_EXIT" = 0 ] && printf '%s' "$POD_LOG" | grep -q SERVING; then
    echo "service account smoke-caller (listed): $POD_LOG"
  else
    echo "service account smoke-caller should succeed: exit $POD_EXIT, $POD_LOG"; ok=1
  fi
  probe smoke-call-as-hello hello
  if [ "$POD_EXIT" != 0 ] && printf '%s' "$POD_LOG" | grep -q 'PermissionDenied'; then
    echo "service account hello (not listed, same pod label): $(printf '%s' "$POD_LOG" | grep -o 'code = PermissionDenied[^"]*' | head -n 1)"
  else
    echo "service account hello should get PERMISSION_DENIED: exit $POD_EXIT, $POD_LOG"; ok=1
  fi
  return $ok
}

# ── AC-2. ─────────────────────────────────────────────────────────────────────────────────────────────────────
ac2_mtls() {
  local port=14191 pf i metrics lines
  k -n sparta port-forward deployment/smoke-grpc "$port:4191" >/dev/null 2>&1 &
  pf=$!
  for i in $(seq 1 20); do metrics="$(curl -fsS "http://127.0.0.1:$port/metrics" 2>/dev/null)" && break; sleep 1; done
  kill "$pf" 2>/dev/null; wait "$pf" 2>/dev/null
  [ -n "$metrics" ] || { echo "could not read smoke-grpc's proxy metrics (port-forward to 4191)"; return 1; }
  lines="$(printf '%s\n' "$metrics" | grep 'tls="true"' | grep "client_id=\"smoke-caller.sparta.$MESH_ID\"")"
  [ -n "$lines" ] || { echo "no inbound metric with tls=\"true\" from smoke-caller"; return 1; }
  echo "smoke-grpc's proxy, inbound from smoke-caller.sparta (mTLS):"
  printf '%s\n' "$lines" | sed 's/{.*//' | sort -u | head -n 5 | sed 's/^/  /'
}

# ── AC-4. ─────────────────────────────────────────────────────────────────────────────────────────────────────
connect() { run_pod "$1" "$2" "" smoke-connect "$AGNHOST_IMAGE" connect "$3" --timeout=5s; }
ac4_network_policy() {
  local ok=0
  connect default smoke-connect hello.sparta.svc.cluster.local:8080
  if [ "$POD_EXIT" != 0 ]; then
    echo "from namespace default (no mesh) to hello:8080: refused ($(printf '%s' "$POD_LOG" | tail -n 1))"
  else
    echo "from namespace default to hello:8080 should be refused, but it connected"; ok=1
  fi
  # The control: the same probe from namespace platform to the port platform may reach.
  connect platform smoke-connect hello-management.sparta.svc.cluster.local:8081
  if [ "$POD_EXIT" = 0 ]; then
    echo "control, from namespace platform to hello's management port 8081: connected"
  else
    echo "control from platform to hello:8081 should connect: exit $POD_EXIT, $POD_LOG"; ok=1
  fi
  return $ok
}

# ── AC-6. ─────────────────────────────────────────────────────────────────────────────────────────────────────
ac6_drain() {
  local pods victim other i min after
  pods="$(hello_pods)"
  [ "$(printf '%s\n' "$pods" | awk '$3 == "True"' | wc -l | tr -d ' ')" = 2 ] \
    && [ "$(printf '%s\n' "$pods" | awk '{print $2}' | sort -u | wc -l | tr -d ' ')" = 2 ] \
    || { echo "needs 2 Ready hello pods on 2 nodes (deploy.sh hello --set replicas=2), found:"; printf '%s\n' "$pods"; return 1; }
  victim="$(printf '%s\n' "$pods" | head -n 1 | awk '{print $2}')"
  other="$(printf '%s\n' "$pods" | awk -v v="$victim" '$2 != v {print $2}' | head -n 1)"
  echo "$victim" >>"$WORK/drained"
  # Ready hello pods, once a second, while the node drains and the pod comes back.
  ( while [ ! -f "$WORK/stop" ]; do hello_ready >>"$WORK/ready"; sleep 1; done ) &
  local watcher=$!
  k drain "$victim" --ignore-daemonsets --delete-emptydir-data --timeout=5m >/dev/null 2>&1 \
    || { touch "$WORK/stop"; wait "$watcher"; k uncordon "$victim" >/dev/null; echo "kubectl drain $victim failed"; return 1; }
  for i in $(seq 1 150); do
    after="$(hello_pods)"
    [ "$(printf '%s\n' "$after" | awk -v o="$other" '$3 == "True" && $2 == o' | wc -l | tr -d ' ')" = 2 ] && break
    sleep 2
  done
  touch "$WORK/stop"; wait "$watcher"
  k uncordon "$victim" >/dev/null
  min="$(sort -n "$WORK/ready" | head -n 1)"
  echo "drained $victim; Ready hello pods sampled $(wc -l <"$WORK/ready" | tr -d ' ') times, never fewer than $min"
  echo "after: $(printf '%s\n' "$after" | awk '{print $1 " on " $2 " (Ready " $3 ")"}' | paste -sd ';' -)"
  [ "$min" -ge 1 ] || return 1
  [ "$(printf '%s\n' "$after" | awk -v o="$other" '$3 == "True" && $2 == o' | wc -l | tr -d ' ')" = 2 ] \
    || { echo "the second pod is not Ready on $other"; return 1; }
}

# ── AC-7. ─────────────────────────────────────────────────────────────────────────────────────────────────────
# hello moves to a new digest under 100 requests/s sent to its Service from inside the cluster (k6_pod): the
# Service spreads them over the pods while they are replaced (Flyway first, then two pods one by one). Each request
# opens its own connection (k6.js NEW_CONNECTIONS): the Service picks a pod per connection, and kept-alive ones
# stayed on the pod being stopped (40 of 30 000 failed). So it checks that a stopping pod gets no new requests and a
# new one only once Ready, as ingress-nginx and Linkerd see it, choosing a pod per request.
ac7_upgrade() {
  new_digest hello || return 1
  k6_pod http://hello.sparta.svc.cluster.local:8080 300s || return 1
  upgrade_under_load hello k6_pod_wait k6_pod_stop
}

# ── AC-10 (GW-01). ────────────────────────────────────────────────────────────────────────────────────────────
# The gateway moves to a new digest under 100 requests/s through ingress-nginx, as users come in. GET /v1/nothing is
# the gateway's own 404, so no service needs to run behind it; anything else (nginx's 502 or 503, a dropped
# connection) is a failed request. Its rolling update, preStop sleep and graceful shutdown are the library chart's.
K6_DOCKER_PID=""
k6_docker_wait() { wait "$K6_DOCKER_PID"; }
k6_docker_stop() { kill "$K6_DOCKER_PID" 2>/dev/null; }
ac10_gateway_upgrade() {
  k -n sparta get deployment gateway >/dev/null 2>&1 || { echo "no gateway (deploy.sh gateway --set replicas=2)"; return 1; }
  new_digest gateway || return 1
  docker run --rm --network kind -v "$SMOKE_DIR:/smoke:ro" -e TARGET=http://sparta-control-plane \
    -e REQUEST_PATH=/v1/nothing -e EXPECT_STATUS=404 -e DURATION=300s \
    "$K6_IMAGE" run --quiet /smoke/k6.js >"$WORK/k6.log" 2>&1 &
  K6_DOCKER_PID=$!
  upgrade_under_load gateway k6_docker_wait k6_docker_stop
}

# ── CON-02. ───────────────────────────────────────────────────────────────────────────────────────────────────
# hello's GET /hello/grpc calls its own HelloService/SayHello through GrpcClients: the Kubernetes Service hello:9090,
# Linkerd (its Server hello-grpc lets only hello's identity in) and the policy's deadline. Through a port-forward to
# hello's Service with a request id R: the answer comes back, and hello's logs show R on the calling side and on the
# serving side.
con02_grpc() {
  local id reply i logs
  id="$("$PY" -c 'import uuid; print(uuid.uuid4())')"
  hello_forward || return 1
  for i in $(seq 1 10); do   # the first call after a rollout may meet a pod that is still connecting
    reply="$(curl -fsS -H "X-Request-Id: $id" "$HELLO_URL/hello/grpc?name=smoke" 2>&1)" && break
    sleep 3
  done
  hello_forward_stop
  echo "reply: $reply"
  case "$reply" in *'"message":"Hello, smoke"'*) ;; *) echo "not Hello, smoke"; return 1 ;; esac
  sleep 2   # the log lines reach kubectl a moment after the reply
  logs="$(k -n sparta logs -l app.kubernetes.io/name=hello -c hello --tail=2000 --prefix 2>/dev/null | grep "$id")"
  printf '%s\n' "$logs" | grep -q '"hello.grpc_called"' || { echo "no hello.grpc_called with request_id $id"; return 1; }
  printf '%s\n' "$logs" | grep -q '"hello.grpc_served"' || { echo "no hello.grpc_served with request_id $id"; return 1; }
  echo "request_id $id logged by the caller and by $(printf '%s\n' "$logs" | grep '"hello.grpc_served"' | cut -d']' -f1 | tr -d '[' | head -n 1)"
}

# ── PLT-09 AC-12. ─────────────────────────────────────────────────────────────────────────────────────────────
# A chart change that makes the readiness probe fail (a copy of the library chart with the probe on /nope), deployed
# the way deploy.sh deploys (helm --rollback-on-failure, Helm 4's --atomic): the upgrade fails, Helm rolls the release
# back by itself, and hello keeps its image, its Ready pods and its answers.
plt09_rollback_on_failure() {
  local lib="$WORK/sparta-service" chart="$WORK/hello-chart" before image_before rc=0 history last prev replicas ready code
  before="$(h -n sparta status hello -o json | "$PY" -c 'import json,sys; print(json.load(sys.stdin)["version"])')"
  image_before="$(k -n sparta get deployment hello -o jsonpath='{.spec.template.spec.containers[?(@.name=="hello")].image}')"
  rm -rf "$lib" "$chart"
  cp -r "$ROOT/deploy/helm/sparta-service" "$lib"
  sed -i 's#path: /actuator/health/readiness#path: /nope#' "$lib/templates/_deployment.tpl"
  grep -q 'path: /nope' "$lib/templates/_deployment.tpl" || { echo "the readiness probe is no longer where this check changes it"; return 1; }
  cp -r "$ROOT/services/hello/chart" "$chart"
  rm -rf "$chart/charts" "$chart/Chart.lock"
  sed -i "s#repository: file://.*#repository: file://../sparta-service#" "$chart/Chart.yaml"   # next to it in $WORK
  h dependency build "$chart" >/dev/null || { echo "helm dependency build of the broken chart failed"; return 1; }
  h upgrade hello "$chart" -n sparta --reuse-values --rollback-on-failure --wait --timeout 90s >"$WORK/ac12.log" 2>&1 || rc=$?
  [ "$rc" != 0 ] || { echo "the upgrade with a readiness probe that fails was accepted"; return 1; }
  history="$(h -n sparta history hello -o json)"
  last="$(printf '%s' "$history" | "$PY" -c 'import json,sys; h=json.load(sys.stdin); print(h[-1]["status"], "|", h[-1]["description"])')"
  prev="$(printf '%s' "$history" | "$PY" -c 'import json,sys; h=json.load(sys.stdin); print(h[-2]["status"])')"
  echo "upgrade failed as it should: $(grep -m1 -io 'error.*' "$WORK/ac12.log" | cut -c1-160)"
  echo "history: revision before $before; the broken one $prev; now $last"
  [ "$prev" = failed ] || { echo "the broken revision is '$prev', not failed"; return 1; }
  case "$last" in "deployed | Rollback to $before"*) ;; *) echo "not rolled back to $before"; return 1 ;; esac
  [ "$(k -n sparta get deployment hello -o jsonpath='{.spec.template.spec.containers[?(@.name=="hello")].image}')" = "$image_before" ] \
    || { echo "hello's image changed"; return 1; }
  k -n sparta rollout status deployment/hello --timeout=120s >/dev/null || { echo "hello is not rolled out again"; return 1; }
  replicas="$(k -n sparta get deployment hello -o jsonpath='{.spec.replicas}')"
  ready="$(k -n sparta get deployment hello -o jsonpath='{.status.readyReplicas}')"
  hello_forward || return 1
  code="$(curl -sS -o "$WORK/hello.out" -w '%{http_code}' "$HELLO_URL/hello")"
  hello_forward_stop
  echo "hello: $ready of $replicas pods Ready, GET /hello $code"
  [ "$ready" = "$replicas" ] && [ "$code" = 200 ] || return 1
}

# ── Run. ──────────────────────────────────────────────────────────────────────────────────────────────────────
say "platform smoke on $CONTEXT"
check AC-1  "install.sh within 8 minutes, platform Available" ac1_install
check AC-12 "a meshed migration Job completes" ac12_migration
check AC-5  "Pod Security restricted refuses root" ac5_pod_security
check setup "smoke-grpc and its allowed calls" smoke_setup
check AC-3  "the mesh refuses an unlisted caller (PERMISSION_DENIED)" ac3_mesh_policy
check AC-2  "mTLS between meshed pods" ac2_mtls
check AC-4  "NetworkPolicy refuses a pod outside the mesh" ac4_network_policy
check CON-02 "hello calls its gRPC method through GrpcClients and the mesh" con02_grpc
check PLT-09 "a release that never gets Ready rolls back by itself (AC-12)" plt09_rollback_on_failure
check AC-6  "a node drain keeps hello up" ac6_drain
check AC-7  "no failed request during an upgrade at 100 rps" ac7_upgrade
check AC-10 "GW-01: no failed request while the gateway is upgraded at 100 rps" ac10_gateway_upgrade

if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
  { echo "### Platform smoke on kind (PLT-11)"; echo; echo "| AC | Check | Result | Time |"; echo "|---|---|---|---|"
    printf '%b' "$ROWS"; } >>"$GITHUB_STEP_SUMMARY"
fi
[ "$FAILED" = 0 ] || fail "$FAILED check(s) failed"
say "every check passed"
