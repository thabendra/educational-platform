#!/usr/bin/env bash
# The cluster platform (PLT-11): namespaces, the pinned tools and the platform manifests, the same way on kind and on
# EKS. Safe to run again: a tool whose chart version and values are unchanged is skipped.
#
#   deploy/platform/install.sh local [--with linkerd] [--with observability]   (deploy/local/scripts/up.sh calls it)
#   deploy/platform/install.sh aws                                             (never run now: CR-01)
#   deploy/platform/install.sh <env> --template <dir> [--with linkerd]         render only, no cluster (CI, AC-8)
#
#   1. the kubectl context must be the environment's cluster (kind-sparta, or the EKS cluster sparta), else it stops;
#      on AWS the cluster's ids come from terraform output of deploy/terraform/envs/aws
#   2. namespaces with their labels (manifests/namespaces.yaml)
#   3. the tools of versions.yaml in order, each with helm upgrade --install --rollback-on-failure --wait --timeout 5m
#      and values/<tool>.yaml + values/<tool>-<env>.yaml (where they exist); Linkerd's identity certificates
#      (manifests/linkerd-identity.yaml) between cert-manager and the Linkerd control plane
#   4. the platform manifests: manifests/common (PriorityClasses) and manifests/<env> (quota, LimitRange, the allowed
#      calls generated from allowed-calls.yaml; on AWS the secret store and KEDA's trigger authentication)
#   5. (aws) the db-bootstrap Job (jobs/db-bootstrap.yaml): the service databases and users on RDS, waited for;
#      locally PLT-02's init.sh made them
#   6. the installed versions, and every Deployment of the tools' namespaces Available
#
# Linkerd: always on AWS; locally only with --with linkerd (its CRDs always, the mesh policies need them).
# A failing chart is rolled back; the script stops and names it. Running it again continues from there.
# --template <dir>: helm template of every tool with the same values and flags, and the manifests as they would be
# applied, into <dir>/NN-<name>.yaml; AWS ids from $SPARTA_TF_OUTPUTS (default ci-terraform-outputs.env).
. "$(dirname "$0")/../local/scripts/lib.sh"

PLATFORM_DIR="$ROOT/deploy/platform"
VERSIONS="$PLATFORM_DIR/versions.yaml"
VALUES="$PLATFORM_DIR/values"
MANIFESTS="$PLATFORM_DIR/manifests"

ENV="${1:-}"
case "$ENV" in
  local|aws) shift ;;
  -h|--help) sed -n '2,24p' "$0"; exit 0 ;;
  *) fail "usage: install.sh <local|aws> [--with linkerd] [--with observability] [--template <dir>] (see --help)" ;;
esac
WITH_LINKERD=false
WITH_OBSERVABILITY=false
TEMPLATE=""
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
    --template)
      [ $# -ge 2 ] || fail "--template needs a folder"
      TEMPLATE="$2"; shift 2 ;;
    *) fail "unknown option $1 (see --help)" ;;
  esac
done
if [ -n "$TEMPLATE" ]; then
  $WITH_OBSERVABILITY && fail "--template renders the platform only (the Grafana stack is deploy/local's)"
  mkdir -p "$TEMPLATE" && rm -f "$TEMPLATE"/*.yaml
fi
rendering() { [ -n "$TEMPLATE" ]; }

# ── 1. The context, and on AWS the cluster's ids. ─────────────────────────────────────────────────────────────
KCTX=""
if ! rendering; then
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
      ;;
  esac
fi
# tf_output <output>: one output of deploy/terraform/envs/aws (names and ids only; outputs.tf there).
TF_OUTPUTS="${SPARTA_TF_OUTPUTS:-}"
rendering && [ -z "$TF_OUTPUTS" ] && TF_OUTPUTS="$PLATFORM_DIR/ci-terraform-outputs.env"
tf_output() {
  if [ -n "$TF_OUTPUTS" ]; then
    sed -n "s/^$1=//p" "$TF_OUTPUTS" | tr -d '\r'
  else
    terraform -chdir="$ROOT/deploy/terraform/envs/aws" output -raw "$1"
  fi
}
if [ "$ENV" = aws ]; then
  for name in region cluster_name vpc_id domain zone_id db_instances; do
    value="$(tf_output "$name")" && [ -n "$value" ] || fail "terraform output $name is empty (deploy/terraform/envs/aws applied?)"
    printf -v "TF_$name" '%s' "$value"
  done
fi
load_versions   # the Grafana stack's chart versions (--with observability), the db-bootstrap Job's image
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

# aws_args <tool>: the flags that carry the cluster's ids (terraform output) into a tool's chart.
aws_args() {
  [ "$ENV" = aws ] || return 0
  case "$1" in
    aws-load-balancer-controller)
      printf '%s\n' --set "clusterName=$TF_cluster_name" --set "region=$TF_region" --set "vpcId=$TF_vpc_id" ;;
    external-dns)
      printf '%s\n' --set "domainFilters[0]=$TF_domain" --set "txtOwnerId=$TF_cluster_name" \
        --set "extraArgs[0]=--zone-id-filter=$TF_zone_id" ;;
    cluster-autoscaler)
      printf '%s\n' --set "autoDiscovery.clusterName=$TF_cluster_name" --set "awsRegion=$TF_region" ;;
  esac
}

# --template: each output file is numbered in install order.
RENDERED=0
next_file() { RENDERED=$((RENDERED + 1)); printf -v OUT_FILE '%s/%02d-%s.yaml' "$TEMPLATE" "$RENDERED" "$1"; }

# render_manifest <file>: the manifest as it is applied (${AWS_REGION} from terraform output, ${POSTGRES_IMAGE} from
# deploy/local/versions.env).
render_manifest() { sed -e "s|\${AWS_REGION}|${TF_region:-}|g" -e "s|\${POSTGRES_IMAGE}|${POSTGRES_IMAGE:-}|g" "$1"; }

# apply_manifests <name> <file>...: kubectl apply (or, rendering, one output file); SKIP when nothing changed.
apply_manifests() {
  local name="$1" f out; shift
  if rendering; then
    next_file "$name"
    for f in "$@"; do render_manifest "$f"; printf '\n---\n'; done >"$OUT_FILE"
    return 0
  fi
  out="$(for f in "$@"; do render_manifest "$f"; printf '\n---\n'; done | kc apply -f -)" || return 1
  printf '%s\n' "$out" | grep -qv unchanged || return $SKIP
}

# install_tool <tool> <namespace> <repo> <chart> <version> [extra helm args...]
# Skipped when the release has this chart version and the same values (their checksum is a release label).
install_tool() {
  local tool="$1" ns="$2" repo="$3" chart="$4" version="$5"; shift 5
  local files=() file sum installed_version installed_sum args=()
  while IFS= read -r file; do [ -n "$file" ] && files+=("$file"); done < <(values_files "$tool")
  for file in "${files[@]}"; do args+=(-f "$file"); done
  if rendering; then
    next_file "$tool"
    helm template "$tool" "$chart" --repo "$repo" --version "$version" -n "$ns" --include-crds \
      --kube-version "${KUBERNETES_VERSION:-1.37.0}" "${args[@]}" "$@" >"$OUT_FILE" \
      || fail "helm template of $tool ($chart $version) failed"
    return 0
  fi
  sum="$( { [ ${#files[@]} -gt 0 ] && cat "${files[@]}"; printf '%s' "$*"; } | sha256sum | cut -c1-16)"
  installed_version="$(hc list -n "$ns" -f "^$tool\$" -o json 2>/dev/null | sed -n "s/.*\"chart\":\"$chart-\([^\"]*\)\".*/\1/p")"
  installed_sum="$(hc get metadata "$tool" -n "$ns" -o json 2>/dev/null | sed -n 's/.*"values-sum":"\([^"]*\)".*/\1/p')"
  [ "$installed_version" = "${version#v}" ] || [ "$installed_version" = "$version" ] || installed_version=""
  [ -n "$installed_version" ] && [ "$installed_sum" = "$sum" ] && return $SKIP
  hc upgrade --install "$tool" "$chart" --repo "$repo" --version "$version" -n "$ns" "${args[@]}" "$@" \
    --labels "values-sum=$sum" --rollback-on-failure --wait --timeout 5m >/dev/null \
    || fail "$tool ($chart $version) failed and was rolled back; the tools before it stay installed. Fix it and run install.sh again."
  INSTALLED="$INSTALLED $tool"
}
INSTALLED=""

# ── 2. Namespaces. ────────────────────────────────────────────────────────────────────────────────────────────
step "namespaces" apply_manifests namespaces "$MANIFESTS/namespaces.yaml"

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
    new_anchor "$dir"
  fi
  {
    echo "LINKERD_TRUST_ANCHOR_CRT=$(base64 <"$dir/ca.crt" | tr -d '\n')"
    echo "LINKERD_TRUST_ANCHOR_KEY=$(base64 <"$dir/ca.key" | tr -d '\n')"
  } >>"$SECRETS_FILE"
  rm -rf "$dir"
}
new_anchor() {  # new_anchor <dir>: ca.key and ca.crt, ECDSA P-256, 10 years (the same as Terraform's on AWS)
  # In the folder with relative paths and no path conversion: Git Bash would turn the subject /CN=... into a
  # Windows path.
  ( cd "$1" && openssl ecparam -name prime256v1 -genkey -noout -out ca.key 2>/dev/null &&
    MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*' openssl req -x509 -new -key ca.key -days 3650 \
      -subj "/CN=root.linkerd.cluster.local" -addext "basicConstraints=critical,CA:TRUE" \
      -addext "keyUsage=critical,keyCertSign,cRLSign" -out ca.crt 2>/dev/null ) \
    || fail "openssl could not make a trust anchor"
}

# The local trust anchor as the Secret linkerd/linkerd-trust-anchor. The values in .secrets.env are already base64,
# as a Secret's data is; no file with the key is written.
local_anchor_secret() {
  local_trust_anchor
  load_secrets
  ANCHOR_PEM="$(printf '%s' "$LINKERD_TRUST_ANCHOR_CRT" | base64 -d)"
  kc apply -f - <<EOF
apiVersion: v1
kind: Secret
type: kubernetes.io/tls
metadata: {name: linkerd-trust-anchor, namespace: linkerd}
data:
  tls.crt: $LINKERD_TRUST_ANCHOR_CRT
  tls.key: $LINKERD_TRUST_ANCHOR_KEY
EOF
}

# On AWS External Secrets makes that Secret from sparta/platform/linkerd-trust-anchor (manifests/aws/secrets.yaml).
aws_anchor_secret() {
  local i
  render_manifest "$MANIFESTS/aws/secrets.yaml" | kc apply -f - || return 1
  for i in $(seq 1 60); do
    ANCHOR_PEM="$(kc -n linkerd get secret linkerd-trust-anchor -o jsonpath='{.data.tls\.crt}' 2>/dev/null | base64 -d)"
    [ -n "$ANCHOR_PEM" ] && return 0
    sleep 2
  done
  fail "External Secrets did not make linkerd/linkerd-trust-anchor (kubectl -n linkerd describe externalsecret linkerd-trust-anchor)"
}

ANCHOR_PEM=""   # the trust anchor's certificate, for the control plane's identityTrustAnchorsPEM
linkerd_identity() {
  local changed=false out i
  if rendering; then
    # A throwaway anchor: the chart only needs a certificate's format.
    local dir; dir="$(mktemp -d)"; new_anchor "$dir"; ANCHOR_PEM="$(tr -d '\r' <"$dir/ca.crt")"; rm -rf "$dir"
    if [ "$ENV" = aws ]; then apply_manifests linkerd-identity "$MANIFESTS/aws/secrets.yaml" "$MANIFESTS/linkerd-identity.yaml"
    else apply_manifests linkerd-identity "$MANIFESTS/linkerd-identity.yaml"; fi
    return 0
  fi
  if [ "$ENV" = aws ]; then out="$(aws_anchor_secret)"; else out="$(local_anchor_secret)"; fi \
    || fail "could not write the Secret linkerd/linkerd-trust-anchor"
  printf '%s\n' "$out" | grep -qv unchanged && changed=true
  [ -n "$ANCHOR_PEM" ] || ANCHOR_PEM="$(kc -n linkerd get secret linkerd-trust-anchor -o jsonpath='{.data.tls\.crt}' | base64 -d)"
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
  while IFS= read -r arg; do [ -n "$arg" ] && extra+=("$arg"); done < <(aws_args "$tool")
  if [ "$tool" = linkerd-control-plane ]; then
    # Not in $(...): the step sets ANCHOR_PEM for the control plane.
    step "linkerd identity" linkerd_identity
    [ -n "$ANCHOR_PEM" ] || ANCHOR_PEM="$(kc -n linkerd get secret linkerd-trust-anchor -o jsonpath='{.data.tls\.crt}' | base64 -d)"
    extra+=(--set-string "identityTrustAnchorsPEM=$ANCHOR_PEM")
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
platform_manifests() {
  local files=() f
  for f in "$MANIFESTS"/common/*.yaml "$MANIFESTS/$ENV"/*.yaml; do [ -f "$f" ] && files+=("$f"); done
  [ ${#files[@]} -gt 0 ] || return $SKIP
  apply_manifests manifests "${files[@]}"
}
step "manifests" platform_manifests

# ── 5. The db-bootstrap Job (aws). ────────────────────────────────────────────────────────────────────────────
# yaml_block <file>: the file as the lines of a YAML block scalar two levels down (4 spaces).
yaml_block() { tr -d '\r' <"$1" | sed 's/^/    /'; }

# db_bootstrap_inputs: the Job's ConfigMap (script, shared SQL, instances) and ExternalSecret (passwords), from
# terraform output db_instances: name|host:port|master secret ARN|database,database per instance.
check_db_instances() {
  local entry name endpoint arn databases
  for entry in $TF_db_instances; do
    IFS='|' read -r name endpoint arn databases <<<"$entry"
    [ -n "$databases" ] && [ "${endpoint##*:}" != "$endpoint" ] \
      || fail "terraform output db_instances: '$entry' is not name|host:port|arn|databases"
  done
}
db_bootstrap_inputs() {
  local entry name endpoint arn databases svc
  cat <<EOF
apiVersion: v1
kind: ConfigMap
metadata:
  name: db-bootstrap
  namespace: platform
  labels: {app.kubernetes.io/name: db-bootstrap, app.kubernetes.io/part-of: sparta}
data:
  db-bootstrap.sh: |
$(yaml_block "$PLATFORM_DIR/jobs/db-bootstrap.sh")
  bootstrap-databases.sql: |
$(yaml_block "$ROOT/deploy/sql/bootstrap-databases.sql")
  instances: |
EOF
  for entry in $TF_db_instances; do
    IFS='|' read -r name endpoint arn databases <<<"$entry"
    printf '    %s %s %s %s\n' "$name" "${endpoint%:*}" "${endpoint##*:}" "$databases"
  done
  cat <<EOF
---
# The RDS master users and the services' database passwords, only in namespace platform (the Job's own Secret).
apiVersion: external-secrets.io/v1
kind: ExternalSecret
metadata:
  name: db-bootstrap
  namespace: platform
  labels: {app.kubernetes.io/name: db-bootstrap, app.kubernetes.io/part-of: sparta}
spec:
  refreshInterval: 1h
  secretStoreRef:
    kind: ClusterSecretStore
    name: aws-secrets-manager
  target:
    name: db-bootstrap
  data:
EOF
  for entry in $TF_db_instances; do
    IFS='|' read -r name endpoint arn databases <<<"$entry"
    printf '    - secretKey: %s.master-%s\n      remoteRef: {key: "%s", property: %s}\n' \
      "$name" username "$arn" username "$name" password "$arn" password
    for svc in ${databases//,/ }; do
      printf '    - secretKey: %s.%s-password\n      remoteRef: {key: sparta/%s/db, property: %s-password}\n' \
        "$svc" app "$svc" app "$svc" migrator "$svc" migrator
    done
  done
}

db_bootstrap() {
  [ "$ENV" = aws ] || return $SKIP   # locally PLT-02's init.sh made the databases
  local job="$PLATFORM_DIR/jobs/db-bootstrap.yaml" i state
  check_db_instances
  if rendering; then
    next_file db-bootstrap
    { db_bootstrap_inputs; printf '\n---\n'; render_manifest "$job"; } >"$OUT_FILE"
    return 0
  fi
  db_bootstrap_inputs | kc apply -f - >/dev/null || return 1
  for i in $(seq 1 60); do
    kc -n platform get secret db-bootstrap >/dev/null 2>&1 && break
    sleep 2
  done
  [ "$i" -lt 60 ] || fail "External Secrets did not make platform/db-bootstrap (kubectl -n platform describe externalsecret db-bootstrap)"
  # A Job can't be changed in place: the last run's goes first, with its pod.
  kc -n platform delete job db-bootstrap --ignore-not-found --cascade=foreground --wait >/dev/null || return 1
  render_manifest "$job" | kc apply -f - >/dev/null || return 1
  for i in $(seq 1 120); do
    state="$(kc -n platform get job db-bootstrap -o jsonpath='{range .status.conditions[?(@.status=="True")]}{.type}{" "}{end}')"
    case " $state " in
      *" Complete "*) return 0 ;;
      *" Failed "*) fail "the db-bootstrap Job failed (kubectl -n platform logs job/db-bootstrap)" ;;
    esac
    sleep 5
  done
  fail "the db-bootstrap Job did not finish within 10 minutes (kubectl -n platform describe job db-bootstrap)"
}
step "db-bootstrap" db_bootstrap

if rendering; then
  echo
  say "Rendered $RENDERED files ($ENV) into $TEMPLATE"
  exit 0
fi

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

# ── 6. Versions and health. ───────────────────────────────────────────────────────────────────────────────────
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
say "Platform installed in ${SECONDS}s"   # the kind smoke checks this against 8 minutes (AC-1)
say "Installed (release, namespace, chart):"
hc list -A -o json | tr '{' '\n' \
  | sed -n 's/.*"name":"\([^"]*\)","namespace":"\([^"]*\)".*"chart":"\([^"]*\)".*/  \1 \2 \3/p' \
  | awk '{printf "  %-24s %-12s %s\n", $1, $2, $3}'
