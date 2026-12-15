#!/usr/bin/env bash
# Linkerd on kind (up.sh --with linkerd): mutual TLS between pods, as on EKS (A-17).
# The trust anchor and issuer certificates are made once with openssl into deploy/local/.linkerd/,
# which git ignores. Sourced by up.sh.

LINKERD_REPO=https://helm.linkerd.io/edge
LINKERD_CERTS="$LOCAL_DIR/.linkerd"

linkerd_certs() {
  [ -f "$LINKERD_CERTS/issuer.crt" ] && return 0
  command -v openssl >/dev/null || { echo "openssl is needed for --with linkerd" >&2; return 1; }
  mkdir -p "$LINKERD_CERTS"
  (
    cd "$LINKERD_CERTS"
    openssl ecparam -name prime256v1 -genkey -noout -out ca.key 2>/dev/null
    openssl req -x509 -new -key ca.key -days 3650 -subj "/CN=root.linkerd.cluster.local" \
      -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign" \
      -out ca.crt 2>/dev/null
    openssl ecparam -name prime256v1 -genkey -noout -out issuer.key 2>/dev/null
    openssl req -new -key issuer.key -subj "/CN=identity.linkerd.cluster.local" -out issuer.csr 2>/dev/null
    printf 'basicConstraints=critical,CA:TRUE,pathlen:0\nkeyUsage=critical,keyCertSign,cRLSign\n' > issuer.ext
    openssl x509 -req -in issuer.csr -CA ca.crt -CAkey ca.key -CAcreateserial -days 365 \
      -extfile issuer.ext -out issuer.crt 2>/dev/null
    rm -f issuer.csr issuer.ext ca.srl
  )
}

install_linkerd() {
  local installed
  installed="$(h list -n linkerd -f '^linkerd-control-plane$' -o json 2>/dev/null | sed -n 's/.*"chart":"linkerd-control-plane-\([^"]*\)".*/\1/p')"
  [ "$installed" = "$LINKERD_CHART_VERSION" ] && return $SKIP
  linkerd_certs
  h upgrade --install linkerd-crds linkerd-crds --repo "$LINKERD_REPO" --version "$LINKERD_CHART_VERSION" \
    -n linkerd --create-namespace --set installGatewayAPI=true --wait --timeout 5m >/dev/null
  h upgrade --install linkerd-control-plane linkerd-control-plane --repo "$LINKERD_REPO" --version "$LINKERD_CHART_VERSION" \
    -n linkerd --set-file identityTrustAnchorsPEM="$LINKERD_CERTS/ca.crt" \
    --set-file identity.issuer.tls.crtPEM="$LINKERD_CERTS/issuer.crt" \
    --set-file identity.issuer.tls.keyPEM="$LINKERD_CERTS/issuer.key" \
    --wait --timeout 10m >/dev/null
  # Pods that started before the mesh get their proxy at the next restart.
  k -n sparta rollout restart deployment >/dev/null 2>&1 || true
}
