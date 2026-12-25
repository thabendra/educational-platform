#!/usr/bin/env bash
# Deploys one service to the local cluster (PLT-02), the same way as on EKS: build the image,
# push it to the local registry, and install the chart by digest. The Flyway Job runs first with
# the service's migrator user. If the release never becomes ready within 10 minutes, Helm rolls it
# back to the last good one by itself (--rollback-on-failure, Helm 4's --atomic; PLT-09 AC-12).
#
#   deploy/local/scripts/deploy.sh <service> [--image <image>@sha256:<digest>] [extra helm arguments]
#   e.g. deploy/local/scripts/deploy.sh hello
#        deploy/local/scripts/deploy.sh hello --set replicas=2
#        deploy/local/scripts/deploy.sh hello --image ghcr.io/<owner>/sparta-hello@sha256:...   (PLT-09 smoke)
# --image: no build; that image is copied into the local registry unchanged, so the cluster runs exactly
# that digest (the image CI built, scanned and attested).
. "$(dirname "$0")/lib.sh"

service="${1:-}"
[ -n "$service" ] || fail "usage: deploy.sh <service> [extra helm arguments]   (a folder under services/)"
shift
from=""
if [ "${1:-}" = --image ]; then
  from="${2:-}"
  [[ "$from" =~ @sha256:[0-9a-f]{64}$ ]] || fail "--image needs <image>@sha256:<digest>, got '$from'"
  shift 2
fi
chart="$ROOT/services/$service/chart"
[ -d "$chart" ] || fail "services/$service/chart does not exist"

guard_aws
load_versions
docker_running
cluster_exists || fail "the cluster is not running; run deploy/local/scripts/up.sh first"

commit="$(git -C "$ROOT" rev-parse HEAD)"
tag="$commit"
[ -z "$(git -C "$ROOT" status --porcelain)" ] || tag="$commit-dirty"   # never latest (NFR-MA-06)
image="localhost:5001/$service"
digest=""

build_image() {
  local extra=""
  [ "$service" = "worker" ] && extra="--build-arg EXTRA_PACKAGES=ffmpeg"    # WRK-01, A-16
  docker build -q -f "$ROOT/deploy/docker/Dockerfile.service" --build-arg SERVICE="$service" \
    --build-arg GIT_COMMIT="$commit" $extra -t "$image:$tag" "$ROOT" >/dev/null
}
push_image() {
  docker push -q "$image:$tag" >/dev/null
  digest="$(docker inspect --format '{{range .RepoDigests}}{{println .}}{{end}}' "$image:$tag" | grep "^$image@" | head -n1 | cut -d@ -f2)"
  [ -n "$digest" ] || { echo "no digest for $image:$tag after the push" >&2; return 1; }
}

# The manifest is copied as it is (crane: no rebuild, no re-push), so its digest stays the same.
copy_image() {
  digest="${from##*@}"
  local copy="sparta-registry:5000/$service:${digest#sha256:}" copied
  crane copy "$from" "$copy" 2>&1 | grep -v "existing blob\|pushed blob" >&2
  [ "${PIPESTATUS[0]}" = 0 ] || return 1
  copied="$(crane digest "$copy")"
  [ "$copied" = "$digest" ] || { echo "the copy of $from has digest '$copied'" >&2; return 1; }
}

if [ -n "$from" ]; then
  step "copy ${from%@*}@${from##*@sha256:}" copy_image
else
  step "image $service:${tag:0:12}" build_image
  step "push to localhost:5001" push_image
fi

chart_dependencies() {
  h dependency update "$chart" >/dev/null   # the library chart is a local folder: always re-read it
}
step "chart dependencies" chart_dependencies

install_chart() {
  local local_values=""
  [ -f "$chart/values-local.yaml" ] && local_values="-f $chart/values-local.yaml"
  h upgrade --install "$service" "$chart" -n sparta \
    -f "$ROOT/deploy/helm/values/local.yaml" $local_values \
    --set image.repository="$image" --set image.digest="$digest" --set-string version="$commit" \
    "$@" --rollback-on-failure --wait --timeout "${DEPLOY_TIMEOUT:-10m}" >/dev/null
}
step "helm upgrade $service" install_chart "$@"

say "$service runs $image@$digest"
k -n sparta get pods -l "app.kubernetes.io/name=$service" -o wide
