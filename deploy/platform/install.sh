#!/usr/bin/env bash
# The cluster platform (PLT-11): namespaces, the pinned tools and the platform manifests, the same way on kind and on
# EKS. Safe to run again: a tool whose chart version and values are unchanged is skipped.
#
#   deploy/platform/install.sh local [--with linkerd] [--with observability]   (deploy/local/scripts/up.sh calls it)
#   deploy/platform/install.sh aws                                             (never run now: CR-01)
#
#   1. the kubectl context must be the environment's cluster (kind-sparta, or the EKS cluster sparta), else it stops
#   2. namespaces with their labels (manifests/namespaces.yaml)
#   3. the tools of versions.yaml in order, each with helm upgrade --install --rollback-on-failure --wait --timeout 5m
#      and values/<tool>.yaml + values/<tool>-<env>.yaml (where they exist); Linkerd's identity certificates
#      (manifests/linkerd-identity.yaml) between cert-manager and the Linkerd control plane
#   4. the platform manifests: manifests/common (PriorityClasses) and manifests/<env> (quota, LimitRange, and the
#      allowed calls generated from allowed-calls.yaml: default-deny NetworkPolicy, Linkerd Servers and policies)
#   5. the installed versions, and every Deployment of the tools' namespaces Available
#
# Linkerd: always on AWS; locally only with --with linkerd (its CRDs always, the mesh policies need them).
# A failing chart is rolled back; the script stops and names it. Running it again continues from there.
. "$(dirname "$0")/../local/scripts/lib.sh"

PLATFORM_DIR="$ROOT/deploy/platform"
VERSIONS="$PLATFORM_DIR/versions.yaml"
VALUES="$PLATFORM_DIR/values"
MANIFESTS="$PLATFORM_DIR/manifests"

ENV="${1:-}"
case "$ENV" in
  local|aws) shift ;;
  -h|--help) sed -n '2,16p' "$0"; exit 0 ;;
  *) fail "usage: install.sh <local|aws> [--with linkerd] [--with observability] (see --help)" ;;
esac
WITH_LINKERD=false
WITH_OBSERVABILITY=false
[ "$ENV" = aws ] && WITH_LINKERD=true
while [ $# -gt 0 ]; do
  case "$1" in
    --with)
      [ $# -ge 2 ] || fail "--with needs linkerd or observability"
      for extra in $(echo "$2" | tr ',' ' '); do
        case "$extra" in
          linkerd) WITH_LINKERD=true ;;
          observability) [ "$ENV" = local ] || fail "--with observability is local only"; WITH_OBSERVABILITY=true ;;
          *) fail "unknown --with $extra (linkerd, observability)" ;;
        esac
      done
      shift 2 ;;
    *) fail "unknown option $1 (see --help)" ;;
  esac
done

# ── 1. The context. ───────────────────────────────────────────────────────────────────────────────────────────
KCTX="$(kubectl config current-context 2>/dev/null || true)"
case "$ENV" in
  local)
    [ "$KCTX" = "$CONTEXT" ] || fail "kubectl context is '${KCTX:-none}', not $CONTEXT: install.sh local runs only on the kind cluster"
    ;;
  aws)
    cluster="$(kubectl config view --minify -o jsonpath='{.contexts[0].context.cluster}' 2>/dev/null || true)"
    case "$cluster" in
      arn:aws*:eks:*:*:cluster/sparta) ;;
      *) fail "kubectl context '${KCTX:-none}' is not the EKS cluster sparta: install.sh aws stops (nothing changed)" ;;
    esac
    fail "the AWS tools (External Secrets, Load Balancer Controller, ExternalDNS, cluster-autoscaler, KEDA) come with a later PLT-11 step"
    ;;
esac
[ "$ENV" = local ] && load_versions   # the Grafana stack's chart versions (--with observability)
kc() { kubectl --context "$KCTX" "$@"; }
hc() { helm --kube-context "$KCTX" "$@"; }

# ── Helpers. ──────────────────────────────────────────────────────────────────────────────────────────────────

# field <line of versions.yaml> <key>
field() { printf '%s' "$1" | sed -n "s/.*[{ ,]$2: *\([^,}]*\).*/\1/p" | sed 's/ *$//'; }

# values_files <tool>: the values files of a tool in this environment, in order.
values_files() {
  local tool="$1" f
  if [ "$tool" = otel-collector ]; then
    # PLT-08's files, where its tests read them: values.yaml alone sends to the debug exporter.
    printf '%s\n' "$ROOT/deploy/helm/otel-collector/values.yaml"
    if [ "$ENV" = aws ]; then printf '%s\n' "$ROOT/deploy/helm/otel-collector/values-aws.yaml"
    elif $WITH_OBSERVABILITY; then printf '%s\n' "$ROOT/deploy/helm/otel-collector/values-local.yaml"; fi
    return
  fi
  for f in "$VALUES/$tool.yaml" "$VALUES/$tool-$ENV.yaml"; do [ -f "$f" ] && printf '%s\n' "$f"; done
  return 0
}

# install_tool <tool> <namespace> <repo> <chart> <version> [extra helm args...]
# Skipped when the release has this chart version and the same values (their checksum is a release label).
install_tool() {
  local tool="$1" ns="$2" repo="$3" chart="$4" version="$5"; shift 5
  local files=() file sum installed_version installed_sum args=()
  while IFS= read -r file; do [ -n "$file" ] && files+=("$file"); done < <(values_files "$tool")
  sum="$( { [ ${#files[@]} -gt 0 ] && cat "${files[@]}"; printf '%s' "$*"; } | sha256sum | cut -c1-16)"
  installed_version="$(hc list -n "$ns" -f "^$tool\$" -o json 2>/dev/null | sed -n "s/.*\"chart\":\"$chart-\([^\"]*\)\".*/\1/p")"
  installed_sum="$(hc get metadata "$tool" -n "$ns" -o json 2>/dev/null | sed -n 's/.*"values-sum":"\([^"]*\)".*/\1/p')"
  [ "$installed_version" = "${version#v}" ] || [ "$installed_version" = "$version" ] || installed_version=""
  [ -n "$installed_version" ] && [ "$installed_sum" = "$sum" ] && return $SKIP
  for file in "${files[@]}"; do args+=(-f "$file"); done
  hc upgrade --install "$tool" "$chart" --repo "$repo" --version "$version" -n "$ns" "${args[@]}" "$@" \
    --labels "values-sum=$sum" --rollback-on-failure --wait --timeout 5m >/dev/null \
    || fail "$tool ($chart $version) failed and was rolled back; the tools before it stay installed. Fix it and run install.sh again."
  INSTALLED="$INSTALLED $tool"
}
INSTALLED=""

# ── 2. Namespaces. ────────────────────────────────────────────────────────────────────────────────────────────
namespaces() {
  local out
  out="$(kc apply -f "$MANIFESTS/namespaces.yaml")"
  printf '%s\n' "$out" | grep -qv unchanged || return $SKIP
}
step "namespaces" namespaces

# ── Linkerd's trust anchor and identity issuer (A-17). ────────────────────────────────────────────────────────
# Locally the trust anchor lives in deploy/local/.secrets.env (base64, one line each), made once with openssl; an
# older checkout's deploy/local/.linkerd/ca.* is taken over, so running meshes keep their identity.
local_trust_anchor() {
  [ -f "$SECRETS_FILE" ] || fail "missing $SECRETS_FILE; run deploy/local/scripts/up.sh first"
  grep -q '^LINKERD_TRUST_ANCHOR_KEY=' "$SECRETS_FILE" && return 0
  command -v openssl >/dev/null || fail "openssl is needed once for Linkerd's trust anchor"
  local dir old="$LOCAL_DIR/.linkerd"
  dir="$(mktemp -d)"
  if [ -f "$old/ca.crt" ] && [ -f "$old/ca.key" ]; then
    cp "$old/ca.crt" "$old/ca.key" "$dir/"
  else
    openssl ecparam -name prime256v1 -genkey -noout -out "$dir/ca.key" 2>/dev/null
    openssl req -x509 -new -key "$dir/ca.key" -days 3650 -subj "/CN=root.linkerd.cluster.local" \
      -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign" \
      -out "$dir/ca.crt" 2>/dev/null
  fi
  {
    echo "LINKERD_TRUST_ANCHOR_CRT=$(base64 <"$dir/ca.crt" | tr -d '\n')"
    echo "LINKERD_TRUST_ANCHOR_KEY=$(base64 <"$dir/ca.key" | tr -d '\n')"
  } >>"$SECRETS_FILE"
  rm -rf "$dir"
}

ANCHOR_PEM=""   # the trust anchor's certificate, for the control plane's identityTrustAnchorsPEM
linkerd_identity() {
  local changed=false out i
  local_trust_anchor
  load_secrets
  ANCHOR_PEM="$(printf '%s' "$LINKERD_TRUST_ANCHOR_CRT" | base64 -d)"
  # The values in .secrets.env are already base64, as a Secret's data is; no file with the key is written.
  out="$(kc apply -f - <<EOF
apiVersion: v1
kind: Secret
type: kubernetes.io/tls
metadata: {name: linkerd-trust-anchor, namespace: linkerd}
data:
  tls.crt: $LINKERD_TRUST_ANCHOR_CRT
  tls.key: $LINKERD_TRUST_ANCHOR_KEY
EOF
)" || fail "could not write the Secret linkerd/linkerd-trust-anchor"
  printf '%s\n' "$out" | grep -qv unchanged && changed=true
  # cert-manager's webhook may need a moment after its chart reports ready.
  for i in $(seq 1 30); do
    out="$(kc apply -f "$MANIFESTS/linkerd-identity.yaml" 2>&1)" && break
    sleep 2
  done
  [ "$i" -lt 30 ] || fail "cert-manager refused the Linkerd issuer: $out"
  printf '%s\n' "$out" | grep -qv unchanged && changed=true
  kc -n linkerd wait --for=condition=Ready certificate/linkerd-identity-issuer --timeout=2m >/dev/null \
    || fail "the Linkerd identity issuer certificate is not Ready (kubectl -n linkerd describe certificate)"
  $changed || return $SKIP
}

# ── 3. The tools, in the order of versions.yaml. ──────────────────────────────────────────────────────────────
while IFS= read -r line <&3; do   # fd 3: helm and kubectl inside the loop can't swallow the list
  case "$line" in ''|'#'*) continue ;; esac
  tool="${line%%:*}"
  env="$(field "$line" env)"
  [ "$env" = both ] || [ "$env" = "$ENV" ] || continue
  case "$tool" in linkerd-cni|linkerd-control-plane) $WITH_LINKERD || continue ;; esac
  extra=()
  if [ "$tool" = linkerd-control-plane ]; then
    step "linkerd identity" linkerd_identity
    [ -n "$ANCHOR_PEM" ] || { load_secrets; ANCHOR_PEM="$(printf '%s' "$LINKERD_TRUST_ANCHOR_CRT" | base64 -d)"; }
    extra=(--set-string "identityTrustAnchorsPEM=$ANCHOR_PEM")
  fi
  # The Grafana stack (local --with observability) before the collector, so its exporters have somewhere to send.
  if [ "$tool" = otel-collector ] && $WITH_OBSERVABILITY; then
    . "$LOCAL_DIR/scripts/observability.sh"
    step "observability" install_observability
  fi
  step "$tool" install_tool "$tool" "$(field "$line" namespace)" "$(field "$line" repo)" "$(field "$line" chart)" \
    "$(field "$line" version)" ${extra[@]+"${extra[@]}"}
done 3<"$VERSIONS"

# ── 4. The platform manifests: manifests/common/*.yaml in both environments, then manifests/<env>/*.yaml. ────
manifests() {
  local files=() f out
  for f in "$MANIFESTS"/common/*.yaml "$MANIFESTS/$ENV"/*.yaml; do [ -f "$f" ] && files+=(-f "$f"); done
  [ ${#files[@]} -gt 0 ] || return $SKIP
  out="$(kc apply "${files[@]}")" || return 1
  printf '%s\n' "$out" | grep -qv unchanged || return $SKIP
}
step "manifests" manifests

# Pods that started before the mesh, or with the old linkerd-init container (before linkerd-cni; Pod Security
# restricted refuses it), get their proxy at a restart. Also after any new control plane.
restart_meshed() {
  $WITH_LINKERD || return $SKIP
  local stale
  stale="$(kc -n sparta get pods -o jsonpath='{range .items[*]}{.metadata.name}{" "}{.spec.initContainers[*].name}{" "}{.spec.containers[*].name}{"\n"}{end}' 2>/dev/null \
           | awk '/ linkerd-init( |$)/ || !/ linkerd-proxy( |$)/ {print $1}')"
  case " $INSTALLED " in *" linkerd-control-plane "*) stale="${stale:-control plane}" ;; esac
  [ -n "$stale" ] && [ -n "$(kc -n sparta get deployment -o name 2>/dev/null)" ] || return $SKIP
  kc -n sparta rollout restart deployment >/dev/null
}
step "restart meshed pods" restart_meshed

# ── 5. Versions and health. ───────────────────────────────────────────────────────────────────────────────────
health() {
  local ns bad=""
  for ns in platform linkerd linkerd-cni; do
    kc get namespace "$ns" >/dev/null 2>&1 || continue
    [ -n "$(kc -n "$ns" get deployment -o name 2>/dev/null)" ] || continue
    kc -n "$ns" wait --for=condition=Available deployment --all --timeout=3m >/dev/null 2>&1 || bad="$bad $ns"
  done
  [ -z "$bad" ] || { kc get deployment -A | grep -E "^($(echo $bad | tr ' ' '|')) " >&2; return 1; }
}
step "every Deployment Available" health
echo
say "Installed (release, namespace, chart):"
hc list -A -o json | tr '{' '\n' \
  | sed -n 's/.*"name":"\([^"]*\)","namespace":"\([^"]*\)".*"chart":"\([^"]*\)".*/  \1 \2 \3/p' \
  | awk '{printf "  %-24s %-12s %s\n", $1, $2, $3}'
