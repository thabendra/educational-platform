#!/usr/bin/env bash
# The Grafana stack on kind (up.sh --with observability): Prometheus, Loki, Tempo and Grafana in
# the platform namespace, small enough for a laptop. Dashboards and alerts are PLT-17; how the
# services send traces and logs is PLT-08. Sourced by up.sh.

OBS_VALUES="$LOCAL_DIR/platform/observability"

install_chart_once() {   # install_chart_once <release> <chart> <repo> <version> <values file>
  local installed
  installed="$(h list -n platform -f "^$1\$" -o json 2>/dev/null | sed -n "s/.*\"chart\":\"$2-\([^\"]*\)\".*/\1/p")"
  [ "$installed" = "$4" ] && return $SKIP
  h upgrade --install "$1" "$2" --repo "$3" --version "$4" -n platform -f "$5" --wait --timeout 10m >/dev/null
}

install_observability() {
  local changed=false rc
  for spec in \
      "prometheus prometheus https://prometheus-community.github.io/helm-charts $PROMETHEUS_CHART_VERSION prometheus.yaml" \
      "loki loki https://grafana.github.io/helm-charts $LOKI_CHART_VERSION loki.yaml" \
      "tempo tempo https://grafana.github.io/helm-charts $TEMPO_CHART_VERSION tempo.yaml" \
      "grafana grafana https://grafana.github.io/helm-charts $GRAFANA_CHART_VERSION grafana.yaml"; do
    set -- $spec
    rc=0
    install_chart_once "$1" "$2" "$3" "$4" "$OBS_VALUES/$5" || rc=$?
    case $rc in 0) changed=true ;; "$SKIP") ;; *) return 1 ;; esac
  done
  say "Grafana: run 'kubectl --context $CONTEXT -n platform port-forward svc/grafana 3000:80', then open http://localhost:3000"
  $changed || return $SKIP
}
