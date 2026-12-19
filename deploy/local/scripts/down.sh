#!/usr/bin/env bash
# Stops the local environment for the day (PLT-02). The cluster and every data volume are kept,
# so up.sh brings everything back in about a minute with the data still there.
#
#   deploy/local/scripts/down.sh
. "$(dirname "$0")/lib.sh"

docker_running

stop_stores() {
  [ -n "$(dc --profile observability ps -q 2>/dev/null)" ] || return $SKIP
  dc --profile observability stop >/dev/null 2>&1
}
step "data stores" stop_stores

stop_cluster() {
  local running="" node
  for node in $NODES; do
    [ "$(docker inspect -f '{{.State.Running}}' "$node" 2>/dev/null)" = "true" ] && running="$running $node"
  done
  [ -n "$running" ] || return $SKIP
  docker stop $running >/dev/null
}
step "kind cluster" stop_cluster

say "Stopped. Data is kept; start again with deploy/local/scripts/up.sh"
