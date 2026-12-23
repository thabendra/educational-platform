#!/usr/bin/env bash
# The tools deploy/local/scripts/up.sh needs, at the versions of deploy/local/versions.env, on a Linux CI runner:
# kind, kubectl, helm, terraform (each checked against its published SHA-256) and tflocal (pip). Into ~/.local/bin,
# which is added to GITHUB_PATH. Used by .github/workflows/platform-smoke.yml.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
. "$ROOT/deploy/local/versions.env"
BIN="$HOME/.local/bin"
mkdir -p "$BIN"
cd "${RUNNER_TEMP:-$(mktemp -d)}"

# fetch <url> <file> <sha256>: download and check.
fetch() {
  curl -fsSL -o "$2" "$1"
  echo "$3  $2" | sha256sum -c --quiet -
}

fetch "https://github.com/kubernetes-sigs/kind/releases/download/v$KIND_VERSION/kind-linux-amd64" kind \
  "$(curl -fsSL "https://github.com/kubernetes-sigs/kind/releases/download/v$KIND_VERSION/kind-linux-amd64.sha256sum" | cut -d' ' -f1)"
install -m 0755 kind "$BIN/kind"

fetch "https://dl.k8s.io/release/v$KUBECTL_VERSION/bin/linux/amd64/kubectl" kubectl \
  "$(curl -fsSL "https://dl.k8s.io/release/v$KUBECTL_VERSION/bin/linux/amd64/kubectl.sha256")"
install -m 0755 kubectl "$BIN/kubectl"

tgz="helm-v${HELM_VERSION}-linux-amd64.tar.gz"
fetch "https://get.helm.sh/$tgz" "$tgz" "$(curl -fsSL "https://get.helm.sh/$tgz.sha256sum" | cut -d' ' -f1)"
tar -xzf "$tgz" -C "$BIN" --strip-components=1 linux-amd64/helm

zip="terraform_${TERRAFORM_VERSION}_linux_amd64.zip"
base="https://releases.hashicorp.com/terraform/$TERRAFORM_VERSION"
fetch "$base/$zip" "$zip" "$(curl -fsSL "$base/terraform_${TERRAFORM_VERSION}_SHA256SUMS" | grep " $zip\$" | cut -d' ' -f1)"
unzip -qo "$zip" terraform -d "$BIN"

pip install --user --quiet "terraform-local==$TFLOCAL_VERSION"

[ -n "${GITHUB_PATH:-}" ] && echo "$BIN" >>"$GITHUB_PATH"
"$BIN/kind" version; "$BIN/kubectl" version --client | head -n 1; "$BIN/helm" version --short; "$BIN/terraform" version | head -n 1
