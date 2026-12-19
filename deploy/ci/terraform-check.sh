#!/usr/bin/env bash
# Terraform check (PLT-09 infra.yml): every file under deploy/terraform is formatted, and every environment
# (deploy/terraform/envs/*) validates: the providers resolve and the configuration is consistent. Nothing is
# planned or applied and no account is used: init runs with -backend=false. The plan comes with PLT-10.
#
#   deploy/ci/terraform-check.sh
#
# Each environment is copied to a temporary folder first, so a laptop's own .terraform folder and state files
# stay untouched. Providers are kept in $TF_PLUGIN_CACHE_DIR (CI caches it). Terraform is a pinned Docker image.
set -uo pipefail

TERRAFORM="hashicorp/terraform:1.17.3@sha256:6d6999dfef9c3b8c2e2b34bd13cd8c5f856b17565933d505c62add4893891a0f"

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
SUMMARY="${GITHUB_STEP_SUMMARY:-}"   # empty: reports go to the console
CACHE="${TF_PLUGIN_CACHE_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/terraform-plugins}"
mkdir -p "$CACHE"

host_path() { if command -v cygpath >/dev/null 2>&1; then cygpath -w "$1"; else printf '%s' "$1"; fi; }
say() { if [ -n "$SUMMARY" ]; then printf '%s\n' "$@" >>"$SUMMARY"; else printf '%s\n' "$@"; fi; }
tf() {  # tf <host folder> <terraform args>...
  local dir="$1"; shift
  MSYS_NO_PATHCONV=1 docker run --rm -v "$(host_path "$dir"):/w" -v "$(host_path "$CACHE"):/plugins" \
    -e TF_PLUGIN_CACHE_DIR=/plugins -e TF_PLUGIN_CACHE_MAY_BREAK_DEPENDENCY_LOCK_FILE=1 -e TF_IN_AUTOMATION=1 \
    -w /w "$TERRAFORM" "$@"
}

[ -d "$ROOT/deploy/terraform" ] || { echo "No deploy/terraform: nothing to check."; exit 0; }
failed=()

out="$(tf "$ROOT/deploy/terraform" fmt -check -recursive -diff 2>&1)" || failed+=("fmt")
if [ -z "$out" ]; then out="All files formatted."; fi
say "### Terraform fmt $([ "${#failed[@]}" = 0 ] && echo ✅ || echo ❌)" "" '```' "$out" '```' ""

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
for env in "$ROOT"/deploy/terraform/envs/*/; do
  [ -d "$env" ] || continue
  name="$(basename "$env")"
  mkdir -p "$work/$name"
  # The configuration only: no .terraform folder, no state, no lock file (not committed, see .gitignore).
  (cd "$env" && find . -name .terraform -prune -o -type f \( -name '*.tf' -o -name '*.tfvars' -o -name '*.json' \) \
    -print | while read -r f; do mkdir -p "$work/$name/$(dirname "$f")"; cp "$f" "$work/$name/$f"; done)
  status=0
  out="$(tf "$work/$name" init -backend=false -input=false -no-color 2>&1)" || status=1
  if [ "$status" = 0 ]; then
    out="$(tf "$work/$name" validate -no-color 2>&1)" || status=1
  fi
  [ "$status" = 0 ] || failed+=("envs/$name")
  say "### Terraform validate envs/$name $([ "$status" = 0 ] && echo ✅ || echo ❌)" "" '```' \
    "$(printf '%s' "$out" | tail -30)" '```' ""
done

if [ ${#failed[@]} -gt 0 ]; then
  echo "Terraform check failed: ${failed[*]}" >&2
  exit 1
fi
echo "Terraform check passed."
