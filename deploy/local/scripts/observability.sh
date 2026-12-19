#!/usr/bin/env bash
# Telemetry on kind. Sourced by up.sh.
#   install_observability  (--with observability): Prometheus, Loki, Tempo and Grafana in the platform
#                          namespace, small enough for a laptop. Dashboards and alerts are PLT-17.
#   install_collector      (always, PLT-08): the OpenTelemetry collector every service sends to. Without the
#                          stack it only prints to its debug exporter, so services start the same way.

OBS_VALUES="$LOCAL_DIR/platform/observability"
COLLECTOR_VALUES="$ROOT/deploy/helm/otel-collector"

# install_chart_once <release> <chart> <repo> <version> <values file>...
# Skips when the release already runs this chart version with the same values files (their checksum is kept
# as a release label), so a changed values file is applied by the next up.sh.
install_chart_once() {
  local release="$1" chart="$2" repo="$3" version="$4"; shift 4
  local sum installed_version installed_sum file values=()
  sum="$(cat "$@" | sha256sum | cut -c1-16)"
  for file in "$@"; do values+=(-f "$file"); done
  installed_version="$(h list -n platform -f "^$release\$" -o json 2>/dev/null | sed -n "s/.*\"chart\":\"$chart-\([^\"]*\)\".*/\1/p")"
  installed_sum="$(h get metadata "$release" -n platform -o json 2>/dev/null | sed -n 's/.*"values-sum":"\([^"]*\)".*/\1/p')"
  [ "$installed_version" = "$version" ] && [ "$installed_sum" = "$sum" ] && return $SKIP
  h upgrade --install "$release" "$chart" --repo "$repo" --version "$version" -n platform "${values[@]}" \
    --labels "values-sum=$sum" --wait --timeout 10m >/dev/null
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

# install_collector <with stack: true|false>
install_collector() {
  local files=("$COLLECTOR_VALUES/values.yaml")
  [ "$1" = true ] && files+=("$COLLECTOR_VALUES/values-local.yaml")
  install_chart_once otel-collector opentelemetry-collector https://open-telemetry.github.io/opentelemetry-helm-charts \
    "$OTEL_COLLECTOR_CHART_VERSION" "${files[@]}"
}
