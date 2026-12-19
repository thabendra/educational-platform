#!/usr/bin/env bash
# Chart check (PLT-09 step 4 "chart"): one service chart must lint and render, in both environments, into manifests
# the Kubernetes API accepts. A typo in a field (readinessProbe.httpGett) or a value only the aws mode uses shows up
# here, not at deploy time.
#
#   deploy/ci/chart-check.sh <chart folder>...        e.g. services/hello/chart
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
R="$(host_path "$ROOT")"
mkdir -p "$CACHE"
docker_in() {  # docker_in <folder relative to the repository> <image> <args>...
  local dir="$1"; shift
  MSYS_NO_PATHCONV=1 docker run --rm -v "$R:/r" -w "/r/$dir" "$@"
}

failed=()
for chart in "$@"; do
  chart="${chart%/}"
  [ -f "$ROOT/$chart/Chart.yaml" ] || { echo "no Chart.yaml in $chart" >&2; failed+=("$chart"); continue; }
  # The release name is the chart's own name (the chart in services/_template is called template).
  name="$(sed -n 's/^name: *//p' "$ROOT/$chart/Chart.yaml" | head -1 | tr -d '"\r ')"
  out="$(docker_in "$chart" "$HELM" dependency build . 2>&1)" \
    || { say "### Chart $name ❌" "" '```' "$out" '```' ""; failed+=("$name"); continue; }

  locals=()
  [ -f "$ROOT/$chart/values-local.yaml" ] && locals=(-f values-local.yaml)
  for mode in local aws; do
    args=(--set "image.digest=$DIGEST" --set "secrets.mode=$mode")
    [ "$mode" = local ] && args=("${locals[@]}" "${args[@]}")
    [ "$mode" = aws ] && [ -f "$ROOT/$chart/values-aws.yaml" ] && args=(-f values-aws.yaml "${args[@]}")
    status=0
    lint="$(docker_in "$chart" "$HELM" lint --strict . "${args[@]}" 2>&1)" || status=1
    rendered="$(docker_in "$chart" "$HELM" template "$name" . --namespace "$name" "${args[@]}" 2>&1)" || status=1
    check=""
    if [ "$status" = 0 ]; then
      check="$(printf '%s\n' "$rendered" | MSYS_NO_PATHCONV=1 docker run --rm -i -v "$(host_path "$CACHE"):/cache" \
        "$KUBECONFORM" -strict -summary -cache /cache \
        -kubernetes-version "$KUBERNETES_VERSION" -schema-location default -schema-location "$CRDS" - 2>&1)" \
        || status=1
    fi
    kinds="$(printf '%s\n' "$rendered" | sed -n 's/^kind: //p' | sort | uniq -c | awk '{printf "%s %s, ", $1, $2}')"
    if [ "$status" = 0 ]; then
      say "### Chart $name ($mode) ✅" "" "${kinds%, }" "" '```' "$check" '```' ""
    else
      failed+=("$name ($mode)")
      say "### Chart $name ($mode) ❌" "" '```' "$(printf '%s\n%s\n%s' "$lint" "$(printf '%s' "$rendered" \
        | grep -iE 'error|failed' | head -20)" "$check" | tail -40)" '```' ""
    fi
  done
done

if [ ${#failed[@]} -gt 0 ]; then
  echo "Chart check failed: ${failed[*]}" >&2
  exit 1
fi
echo "Chart check passed."
