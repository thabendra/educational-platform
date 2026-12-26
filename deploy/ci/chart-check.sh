#!/usr/bin/env bash
# Chart check (PLT-09 step 4 "chart"): one service chart must lint and render, in both environments, into manifests
# the Kubernetes API accepts. A typo in a field (readinessProbe.httpGett) or a value only the aws mode uses shows up
# here, not at deploy time.
#
#   deploy/ci/chart-check.sh <chart folder>...        e.g. services/hello/chart
#   deploy/ci/chart-check.sh --scaling [<chart>]      the scaling templates (PLT-11 AC-11), see below
#
# Per chart: helm dependency build (the library chart deploy/helm/sparta-service), then for local values and for
# aws mode: helm lint --strict, helm template, kubeconform -strict against the Kubernetes version of the kind
# cluster (deploy/local/versions.env). CRDs (ExternalSecret, ...) are checked against the community CRD catalogue.
# A placeholder image digest is given: the real one only exists after the image is built, and the chart only needs
# its format. Tools are Docker images pinned by digest.
set -uo pipefail

HELM="alpine/helm:4.3.3@sha256:7a67b35df96f2ebc295072d4748a82853224c8ea70eed5aaddc107482d0589ba"
KUBECONFORM="ghcr.io/yannh/kubeconform:v0.8.0-alpine@sha256:6b90a5f23d846140ce0194fe050b1995e546eba938f3a6bf10c039dd5e24588f"
KUBERNETES_VERSION="${KUBERNETES_VERSION:-1.37.0}"   # kindest/node in deploy/local/versions.env
DIGEST="sha256:0000000000000000000000000000000000000000000000000000000000000000"
# Downloaded schemas are kept here; CI caches the folder between runs.
CACHE="${KUBECONFORM_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/kubeconform}"
CRDS='https://raw.githubusercontent.com/datreeio/CRDs-catalog/main/{{.Group}}/{{.ResourceKind}}_{{.ResourceAPIVersion}}.json'

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
SUMMARY="${GITHUB_STEP_SUMMARY:-}"   # empty: reports go to the console
[ $# -gt 0 ] || { echo "usage: $0 <chart folder>..." >&2; exit 2; }

host_path() { if command -v cygpath >/dev/null 2>&1; then cygpath -w "$1"; else printf '%s' "$1"; fi; }
say() { if [ -n "$SUMMARY" ]; then printf '%s\n' "$@" >>"$SUMMARY"; else printf '%s\n' "$@"; fi; }
# A failure goes to the job summary and, in CI, to the log as well: the log is what a red check shows first.
say_failed() { say "$@"; [ -z "$SUMMARY" ] || printf '%s\n' "$@" >&2; }
R="$(host_path "$ROOT")"
mkdir -p "$CACHE"
docker_in() {  # docker_in <folder relative to the repository> <image> <args>...
  local dir="$1"; shift
  MSYS_NO_PATHCONV=1 docker run --rm -v "$R:/r" -w "/r/$dir" "$@"
}
# validate [<kubeconform flags>...] < manifests: kubeconform -strict with the schema cache, against the cluster's
# Kubernetes version and the CRD catalogue; prints its output. Schemas are downloaded from raw.githubusercontent.com,
# which answers 429 when many runners download at once (right after a merge): when a download failed, it waits and
# tries once more. A wrong manifest fails both times; a refused download only the first time.
DOWNLOAD_ERROR='download|could not find schema|429|too many requests|timeout|connection reset|EOF'
RETRY_PAUSE="${KUBECONFORM_RETRY_PAUSE_SEC:-30}"
validate() {
  local input out attempt
  input="$(cat)"
  for attempt in 1 2; do
    if out="$(printf '%s\n' "$input" | MSYS_NO_PATHCONV=1 docker run --rm -i -v "$(host_path "$CACHE"):/cache" \
        "$KUBECONFORM" -strict -cache /cache -kubernetes-version "$KUBERNETES_VERSION" \
        -schema-location default -schema-location "$CRDS" "$@" - 2>&1)"; then
      printf '%s\n' "$out"
      return 0
    fi
    if [ "$attempt" = 2 ] || ! grep -qiE "$DOWNLOAD_ERROR" <<<"$out"; then
      break
    fi
    echo "kubeconform: a schema download failed; trying again in ${RETRY_PAUSE}s" >&2
    sleep "$RETRY_PAUSE"
  done
  printf '%s\n' "$out"
  return 1
}

failed=()

# ── --scaling: the library chart's scaling (PLT-11 AC-11, §9.2), rendered through a real chart (default hello). ──
#   aws default        a HorizontalPodAutoscaler 2–4 at CPU 70 %, and no replicas in the Deployment
#   local values       (deploy/helm/values/local.yaml) no autoscaler, replicas 1
#   examples/chat-aws  a ScaledObject 2–6 with the aws-cloudwatch trigger on chat_open_sockets, no HPA
#   examples/worker-aws  a ScaledObject 0–10 with the aws-sqs-queue trigger, priority sparta-batch
# Each rendering also passes kubeconform (KEDA's CRD from the catalogue).
doc() {  # doc <rendered> <kind>: that kind's document
  printf '%s\n' "$1" | awk -v k="kind: $2" '/^---/ {if (hit) exit; buf=""; next} {buf = buf $0 "\n"} $0 == k {hit=1} END {if (hit) printf "%s", buf}'
}
expect() {  # expect <case> <text> <line pattern>... : every pattern must match a line of text
  local name="$1" text="$2" p; shift 2
  for p in "$@"; do
    printf '%s\n' "$text" | grep -qE "^ *$p\$" || { scaling_failed+=("$name: no line '$p'"); }
  done
}
absent() {  # absent <case> <text> <line pattern>
  ! printf '%s\n' "$2" | grep -qE "^ *$3\$" || scaling_failed+=("$1: unexpected line '$3'")
}
scaling_check() {
  local chart="${1:-services/hello/chart}" name r out d s
  scaling_failed=()
  name="$(sed -n 's/^name: *//p' "$ROOT/$chart/Chart.yaml" | head -1 | tr -d '"\r ')"
  out="$(docker_in "$chart" "$HELM" dependency build . 2>&1)" || { say_failed "### Scaling ❌" '```' "$out" '```'; return 1; }
  render() {  # render <case> <helm args>...
    local case="$1"; shift
    r="$(docker_in "$chart" "$HELM" template "$name" . --namespace sparta --set "image.digest=$DIGEST" "$@" 2>&1)" \
      || { scaling_failed+=("$case: helm template failed: $(printf '%s' "$r" | tail -3)"); r=""; return 1; }
    out="$(printf '%s\n' "$r" | validate)" \
      || scaling_failed+=("$case: kubeconform refused it: $(printf '%s' "$out" | grep -v '^Summary' | head -5)")
  }
  local lib=/r/deploy/helm/sparta-service/examples
  if render "aws default" --set secrets.mode=aws; then
    d="$(doc "$r" HorizontalPodAutoscaler)"
    expect "aws default" "$d" "minReplicas: 2" "maxReplicas: 4" "averageUtilization: 70"
    absent "aws default" "$(doc "$r" Deployment)" "replicas: [0-9]+"
    expect "aws default" "$(doc "$r" Deployment)" "priorityClassName: sparta-standard" \
      "whenUnsatisfiable: DoNotSchedule" "nodeTaintsPolicy: Honor"
  fi
  if render "local" -f /r/deploy/helm/values/local.yaml; then
    [ -z "$(doc "$r" HorizontalPodAutoscaler)$(doc "$r" ScaledObject)" ] || scaling_failed+=("local: an autoscaler")
    expect "local" "$(doc "$r" Deployment)" "replicas: 1"
  fi
  if render "chat example" --set secrets.mode=aws -f "$lib/chat-aws.yaml"; then
    s="$(doc "$r" ScaledObject)"
    expect "chat example" "$s" "minReplicaCount: 2" "maxReplicaCount: 6" "- type: aws-cloudwatch" \
      "metricName: chat_open_sockets" "targetMetricValue: \"400\"" "kind: ClusterTriggerAuthentication"
    [ -z "$(doc "$r" HorizontalPodAutoscaler)" ] || scaling_failed+=("chat example: an HPA next to KEDA")
    absent "chat example" "$(doc "$r" Deployment)" "replicas: [0-9]+"
  fi
  if render "worker example" --set secrets.mode=aws -f "$lib/worker-aws.yaml"; then
    s="$(doc "$r" ScaledObject)"
    expect "worker example" "$s" "minReplicaCount: 0" "maxReplicaCount: 10" "- type: aws-sqs-queue" "queueLength: \"1\""
    expect "worker example" "$(doc "$r" Deployment)" "priorityClassName: sparta-batch"
  fi
  if [ ${#scaling_failed[@]} -eq 0 ]; then
    say "### Scaling (library chart through $name) ✅" "" "aws default (HPA 2–4, CPU 70 %), local (no autoscaler), chat (KEDA 2–6, chat_open_sockets), worker (KEDA 0–10, aws-sqs-queue)" ""
    return 0
  fi
  say_failed "### Scaling (library chart through $name) ❌" "" "$(printf -- '- %s\n' "${scaling_failed[@]}")" ""
  return 1
}
# ── --platform (PLT-11 AC-8): deploy/platform as install.sh would apply it, per environment: every tool of
#    versions.yaml through helm template with its values and flags (aws: the ids of ci-terraform-outputs.env), and the
#    manifests; each file through kubeconform. Custom resources (Linkerd, External Secrets, KEDA, ...) are checked
#    against the CRD catalogue; the charts' own CRD definitions are skipped (kubeconform has no schema for that kind;
#    the API server validates them). Needs helm on the PATH (CI installs the version of deploy/local/versions.env). ───────────────────────────────
if [ "${1:-}" = --platform ]; then
  bad=0
  for env in local aws; do
    dir="$(mktemp -d)"
    with=(); [ "$env" = local ] && with=(--with linkerd)
    if ! out="$(KUBERNETES_VERSION="$KUBERNETES_VERSION" bash "$ROOT/deploy/platform/install.sh" "$env" "${with[@]}" --template "$dir" 2>&1)"; then
      say_failed "- ❌ install.sh $env --template" '```' "$out" '```'; bad=1; continue
    fi
    for f in "$dir"/*.yaml; do
      name="$env/$(basename "$f")"
      if out="$(validate -summary -skip CustomResourceDefinition <"$f")"; then
        say "- ✅ $name: $(printf '%s' "$out" | tail -1 | sed 's/^Summary: //')"
      else
        say_failed "- ❌ $name" '```' "$(printf '%s\n' "$out" | grep -v '^Summary' | head -20)" '```'; bad=1
      fi
    done
    rm -rf "$dir"
  done
  [ $bad -eq 0 ] || { echo "Platform manifests check failed" >&2; exit 1; }
  echo "Platform manifests check passed."
  exit 0
fi
if [ "${1:-}" = --scaling ]; then
  shift
  scaling_check "$@" || { echo "Scaling check failed" >&2; exit 1; }
  echo "Scaling check passed."
  exit 0
fi

for chart in "$@"; do
  chart="${chart%/}"
  [ -f "$ROOT/$chart/Chart.yaml" ] || { echo "no Chart.yaml in $chart" >&2; failed+=("$chart"); continue; }
  # The release name is the chart's own name (the chart in services/_template is called template).
  name="$(sed -n 's/^name: *//p' "$ROOT/$chart/Chart.yaml" | head -1 | tr -d '"\r ')"
  out="$(docker_in "$chart" "$HELM" dependency build . 2>&1)" \
    || { say_failed "### Chart $name ❌" "" '```' "$out" '```' ""; failed+=("$name"); continue; }

  locals=()
  [ -f "$ROOT/$chart/values-local.yaml" ] && locals=(-f values-local.yaml)
  for mode in local aws; do
    args=(--set "image.digest=$DIGEST" --set "secrets.mode=$mode")
    [ "$mode" = local ] && args=("${locals[@]}" "${args[@]}")
    [ "$mode" = aws ] && [ -f "$ROOT/$chart/values-aws.yaml" ] && args=(-f values-aws.yaml "${args[@]}")
    # Stand-ins for values the aws deploy takes from terraform output (the gateway's Ingress), as ci-terraform-outputs.env.
    [ "$mode" = aws ] && [ -f "$ROOT/$chart/ci-aws.yaml" ] && args=(-f ci-aws.yaml "${args[@]}")
    status=0
    lint="$(docker_in "$chart" "$HELM" lint --strict . "${args[@]}" 2>&1)" || status=1
    rendered="$(docker_in "$chart" "$HELM" template "$name" . --namespace "$name" "${args[@]}" 2>&1)" || status=1
    check=""
    if [ "$status" = 0 ]; then
      check="$(printf '%s\n' "$rendered" | validate -summary)" || status=1
    fi
    kinds="$(printf '%s\n' "$rendered" | sed -n 's/^kind: //p' | sort | uniq -c | awk '{printf "%s %s, ", $1, $2}')"
    if [ "$status" = 0 ]; then
      say "### Chart $name ($mode) ✅" "" "${kinds%, }" "" '```' "$check" '```' ""
    else
      failed+=("$name ($mode)")
      say_failed "### Chart $name ($mode) ❌" "" '```' "$(printf '%s\n%s\n%s' "$lint" "$(printf '%s' "$rendered" \
        | grep -iE 'error|failed' | head -20)" "$check" | tail -40)" '```' ""
    fi
  done
done

if [ ${#failed[@]} -gt 0 ]; then
  echo "Chart check failed: ${failed[*]}" >&2
  exit 1
fi
echo "Chart check passed."
