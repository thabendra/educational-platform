#!/usr/bin/env bash
# Secret, dependency and Terraform scans (PLT-09, PLT-10, NFR-SE-09, NFR-SE-11). Docker images pinned by digest; the same on a laptop.
#
#   deploy/ci/security-scan.sh secrets [<git log range>]   gitleaks over the commits of the range (base..head),
#                                                         or over the whole history without one (weekly)
#   deploy/ci/security-scan.sh deps <name> <lockfile>...  Trivy over exactly these gradle.lockfile(s); fails on a
#                                                         HIGH or CRITICAL vulnerability that has a fixed version
#                                                         (deploy/ci/trivy-report.py); accepted findings: .trivyignore
#   deploy/ci/security-scan.sh image <name> <image>       Trivy over an image of the local Docker (operating system
#                                                         packages and jars), same rules; main's image job, before push
#   deploy/ci/security-scan.sh config                     Trivy over the Terraform of every deploy/terraform/envs/*;
#                                                         fails on a HIGH or CRITICAL misconfiguration (PLT-10 AC-3);
#                                                         accepted ones inline: #trivy:ignore:<ID>:exp:<date>
#
# e.g.  deploy/ci/security-scan.sh secrets origin/main..HEAD
#       deploy/ci/security-scan.sh deps hello services/hello/gradle.lockfile libs/*/gradle.lockfile settings-gradle.lockfile
# Reports go to $GITHUB_STEP_SUMMARY (else stdout). Trivy's database is kept in $TRIVY_CACHE_DIR (default
# ~/.cache/trivy; CI caches it for a day) and comes from GitHub's registry, or AWS's mirror when that one refuses.
set -euo pipefail

GITLEAKS="zricethezav/gitleaks:v8.30.1@sha256:c00b6bd0aeb3071cbcb79009cb16a60dd9e0a7c60e2be9ab65d25e6bc8abbb7f"
TRIVY="aquasec/trivy:0.77.0@sha256:6c905f47039ccead7e05e9c452b9a880e02d5a410d7eb6b70fa71fd9f7f54a36"
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
SUMMARY="${GITHUB_STEP_SUMMARY:-}"   # empty: reports go to the console

# Docker on Windows (Git Bash) needs Windows paths for volumes and no path conversion of the arguments.
host_path() { if command -v cygpath >/dev/null 2>&1; then cygpath -w "$1"; else printf '%s' "$1"; fi; }

secrets() {
  local range="${1:-}" out
  out="$(mktemp -d)"
  local args=(git /repo --redact --no-banner --exit-code 1 --report-format json --report-path /out/gitleaks.json)
  [ -n "$range" ] && args+=(--log-opts "$range")
  local status=0
  # safe.directory: the checkout belongs to another user than the container's.
  MSYS_NO_PATHCONV=1 docker run --rm -v "$(host_path "$ROOT"):/repo" -v "$(host_path "$out"):/out" \
    -e GIT_CONFIG_COUNT=1 -e GIT_CONFIG_KEY_0=safe.directory -e GIT_CONFIG_VALUE_0='*' \
    "$GITLEAKS" "${args[@]}" || status=$?
  REPORT="$out/gitleaks.json" RANGE="${range:-the whole history}" OUT="$SUMMARY" python3 - <<'PY'
import json, os
path = os.environ["REPORT"]
findings = json.load(open(path, encoding="utf-8")) if os.path.isfile(path) and os.path.getsize(path) else []
import sys
with (open(os.environ["OUT"], "a", encoding="utf-8") if os.environ["OUT"] else sys.stdout) as out:
    out.write(f"### Secrets (gitleaks): {os.environ['RANGE']}\n\n")
    if not findings:
        out.write("No secret found.\n\n")
    else:
        out.write(f"**{len(findings)} secret(s) found** (values redacted). Remove them from the branch's history "
                  "and rotate the secret; a fake value for a test must not look like a real key.\n\n"
                  "| Rule | File | Line | Commit |\n|---|---|---|---|\n")
        for f in findings:
            out.write(f"| {f.get('RuleID')} | `{f.get('File')}` | {f.get('StartLine')} | {f.get('Commit', '')[:7]} |\n")
        out.write("\n")
PY
  rm -rf "$out"
  if [ "$status" = 1 ]; then echo "gitleaks: secrets found" >&2; exit 1; fi
  if [ "$status" != 0 ]; then echo "gitleaks failed (exit $status)" >&2; exit "$status"; fi
}

deps() {
  local name="$1"
  shift
  # Only the named lockfiles, in their folders: the scan sees exactly what this pipeline builds.
  local stage out cache="${TRIVY_CACHE_DIR:-$HOME/.cache/trivy}"
  stage="$(mktemp -d)"
  out="$(mktemp -d)"
  mkdir -p "$cache"
  local file target count=0
  for file in "$@"; do
    [ -f "$ROOT/$file" ] || { echo "no such lockfile: $file" >&2; exit 2; }
    # Trivy only knows files named gradle.lockfile: settings-gradle.lockfile becomes settings-gradle/gradle.lockfile.
    target="$file"
    [ "$(basename "$file")" = gradle.lockfile ] || target="${file%.lockfile}/gradle.lockfile"
    mkdir -p "$stage/$(dirname "$target")"
    cp "$ROOT/$file" "$stage/$target"
    # Trivy reports only lockfiles with dependencies; count those, to notice one it didn't read.
    if grep -qv -e '^#' -e '^empty=' "$ROOT/$file"; then count=$((count + 1)); fi
  done
  if [ -f "$ROOT/.trivyignore" ]; then
    cp "$ROOT/.trivyignore" "$out/.trivyignore"
  else
    : >"$out/.trivyignore"
  fi

  MSYS_NO_PATHCONV=1 docker run --rm -v "$(host_path "$stage"):/scan:ro" -v "$(host_path "$out"):/out" \
    -v "$(host_path "$cache"):/cache" "$TRIVY" fs --quiet --cache-dir /cache \
    --db-repository ghcr.io/aquasecurity/trivy-db:2,public.ecr.aws/aquasecurity/trivy-db:2 \
    --java-db-repository ghcr.io/aquasecurity/trivy-java-db:1,public.ecr.aws/aquasecurity/trivy-java-db:1 \
    --scanners vuln --severity HIGH,CRITICAL --ignorefile /out/.trivyignore \
    --format json --output /out/trivy.json /scan

  local status=0
  python3 "$ROOT/deploy/ci/trivy-report.py" --name "$name" --expected "$count" ${SUMMARY:+--summary "$SUMMARY"} \
    "$out/trivy.json" || status=$?
  rm -rf "$stage" "$out"
  exit "$status"
}

image() {
  # The image from the local Docker (built, not pushed yet): saved to a file, so Trivy needs no Docker socket.
  # The jars need Trivy's Java database (about 1 GB, cached). On a slow line, check only the operating system:
  # TRIVY_IMAGE_ARGS="--pkg-types os" deploy/ci/security-scan.sh image hello sparta-hello:local
  local name="$1" ref="$2" out cache="${TRIVY_CACHE_DIR:-$HOME/.cache/trivy}" extra=()
  read -r -a extra <<<"${TRIVY_IMAGE_ARGS:-}"
  out="$(mktemp -d)"
  mkdir -p "$cache"
  if [ -f "$ROOT/.trivyignore" ]; then cp "$ROOT/.trivyignore" "$out/.trivyignore"; else : >"$out/.trivyignore"; fi
  docker save "$ref" -o "$out/image.tar"

  MSYS_NO_PATHCONV=1 docker run --rm -v "$(host_path "$out"):/out" -v "$(host_path "$cache"):/cache" \
    "$TRIVY" image --quiet --timeout 15m --cache-dir /cache --input /out/image.tar "${extra[@]}" \
    --db-repository ghcr.io/aquasecurity/trivy-db:2,public.ecr.aws/aquasecurity/trivy-db:2 \
    --java-db-repository ghcr.io/aquasecurity/trivy-java-db:1,public.ecr.aws/aquasecurity/trivy-java-db:1 \
    --scanners vuln --severity HIGH,CRITICAL --ignorefile /out/.trivyignore \
    --format json --output /out/trivy.json

  local status=0
  python3 "$ROOT/deploy/ci/trivy-report.py" --image --name "$name" ${SUMMARY:+--summary "$SUMMARY"} \
    "$out/trivy.json" || status=$?
  rm -rf "$out"
  exit "$status"
}

config() {
  # Terraform misconfigurations (PLT-10 AC-3), env by env: an env with its ci.tfvars shows trivy what CI plans, and
  # every module is checked through the envs that call it (a module on its own has no inputs, so trivy would miss
  # the settings of for_each resources). Accepted findings are inline, on the resource itself, with a reason and an
  # expiry: "#trivy:ignore:<ID>:exp:<date>"; an expired one fails again (the weekly run sees it without a change).
  local cache="${TRIVY_CACHE_DIR:-$HOME/.cache/trivy}" dir env vars out status=0 result
  mkdir -p "$cache"
  for dir in "$ROOT"/deploy/terraform/envs/*/; do
    env="$(basename "$dir")"
    vars=()
    [ -f "$dir/ci.tfvars" ] && vars=(--tf-vars "/scan/envs/$env/ci.tfvars")
    result=0
    out="$(MSYS_NO_PATHCONV=1 docker run --rm -v "$(host_path "$ROOT/deploy/terraform"):/scan:ro" \
      -v "$(host_path "$cache"):/cache" "$TRIVY" config --quiet --cache-dir /cache --skip-dirs '**/.terraform' \
      --severity HIGH,CRITICAL --exit-code 1 ${vars[@]+"${vars[@]}"} --format table "/scan/envs/$env" 2>&1)" || result=$?
    [ "$result" = 0 ] || status=1
    local mark="✅"; [ "$result" = 0 ] || mark="❌"
    local text
    text="$(printf '### Terraform misconfigurations (trivy config): envs/%s %s\n\n```\n%s\n```\n' "$env" "$mark" \
      "${out:-No HIGH or CRITICAL finding.}")"
    if [ -n "$SUMMARY" ]; then printf '%s\n\n' "$text" >>"$SUMMARY"; fi
    printf '%s\n' "$text"
  done
  exit "$status"
}

case "${1:-}" in
  secrets) shift; secrets "$@" ;;
  config) config ;;
  deps) shift; [ $# -ge 2 ] || { echo "usage: $0 deps <name> <lockfile>..." >&2; exit 2; }; deps "$@" ;;
  image) shift; [ $# -eq 2 ] || { echo "usage: $0 image <name> <image>" >&2; exit 2; }; image "$@" ;;
  *) echo "usage: $0 secrets [<git log range>] | deps <name> <lockfile>... | image <name> <image> | config" >&2
     exit 2 ;;
esac
