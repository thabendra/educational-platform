#!/usr/bin/env bash
# Starts fresh (PLT-02): deletes the kind cluster, the containers and their data volumes, and the
# local Terraform state. The passwords in .secrets.env are kept unless --secrets is given.
#
#   deploy/local/scripts/reset.sh [--yes] [--secrets]
#
# Then: deploy/local/scripts/up.sh
. "$(dirname "$0")/lib.sh"

YES=false
SECRETS=false
for arg in "$@"; do
  case "$arg" in
    --yes) YES=true ;;
    --secrets) SECRETS=true ;;
    -h|--help) sed -n '2,8p' "$0"; exit 0 ;;
    *) fail "unknown option $arg (see --help)" ;;
  esac
done

if ! $YES; then
  printf 'This deletes the SPARTA cluster and ALL local data (databases, Redis, registry images). Continue? [y/N] '
  read -r answer
  case "$answer" in y|Y|yes|YES) ;; *) say "Nothing was deleted."; exit 0 ;; esac
fi

docker_running

delete_cluster() {
  cluster_exists || return $SKIP
  kind delete cluster --name "$CLUSTER" >/dev/null 2>&1
}
step "kind cluster" delete_cluster

delete_stores() {
  [ -n "$(docker ps -aq --filter label=com.docker.compose.project=sparta)$(docker volume ls -q --filter label=com.docker.compose.project=sparta)" ] || return $SKIP
  # Compose needs the variables to read the file; if they are gone, remove by label instead.
  dc --profile observability down --volumes --remove-orphans >/dev/null 2>&1 || {
    docker rm -f $(docker ps -aq --filter label=com.docker.compose.project=sparta) >/dev/null 2>&1 || true
    docker volume rm $(docker volume ls -q --filter label=com.docker.compose.project=sparta) >/dev/null 2>&1 || true
  }
}
step "data stores and volumes" delete_stores

delete_state() {
  local found=false f
  for f in "$TERRAFORM_DIR"/terraform.tfstate* "$TERRAFORM_DIR"/localstack_providers_override.tf "$LOCAL_DIR/.linkerd"; do
    [ -e "$f" ] && { rm -rf "$f"; found=true; }
  done
  $found || return $SKIP
}
step "local terraform state" delete_state

delete_secrets() {
  $SECRETS || return $SKIP
  [ -f "$SECRETS_FILE" ] || return $SKIP
  rm -f "$SECRETS_FILE"
}
step "secrets file" delete_secrets

say "Everything is deleted. Start again with deploy/local/scripts/up.sh"
