#!/usr/bin/env bash
# What runs locally and whether it is healthy (PLT-02): containers, nodes with their zones, pods.
#
#   deploy/local/scripts/status.sh
. "$(dirname "$0")/lib.sh"

docker_running

echo "== Containers"
docker ps -a --filter label=com.docker.compose.project=sparta --filter name=sparta- \
  --format 'table {{.Names}}\t{{.Status}}\t{{.Ports}}'
for node in $NODES; do
  docker ps -a --filter "name=^$node\$" --format '{{.Names}}\t{{.Status}}'
done

if ! cluster_exists; then
  echo; say "No kind cluster; run deploy/local/scripts/up.sh"
  exit 0
fi

echo; echo "== Nodes"
k get nodes -L topology.kubernetes.io/zone 2>/dev/null || say "The cluster is stopped; run deploy/local/scripts/up.sh"

echo; echo "== Pods"
k get pods -n sparta -o wide 2>/dev/null
k get pods -n platform 2>/dev/null
k get pods -n linkerd 2>/dev/null || true
