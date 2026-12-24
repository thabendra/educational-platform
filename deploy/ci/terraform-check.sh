#!/usr/bin/env bash
# Terraform check (PLT-09 infra.yml, PLT-10): nothing is ever applied to AWS (CR-01).
#
#   deploy/ci/terraform-check.sh
#
#   all of deploy/terraform   fmt -check; terraform-rules.py (no AWS data source outside envs/local, AC-4; no tfvars
#                             besides ci.tfvars, AC-10)
#   modules with *.tftest.hcl terraform test with a mock provider, offline (PLT-12 messaging)
#   every envs/<env>          init -backend=false against the committed .terraform.lock.hcl, validate
#   envs with a ci.tfvars     tflint (AWS ruleset, modules included); an OFFLINE plan with the fake credentials
#   (aws, bootstrap)          test/test and ci.tfvars (offline_plan = true); its JSON goes to $PLAN_DIR/<env>.json
#                             (default: build/terraform-plans) for the job artifact
#   every plan                plan-summary.py: counts per module and type, the AC checks (see that script)
#
# The tree is copied to a temporary folder first, so a laptop's own .terraform folders and state stay untouched.
# Providers are kept in $TF_PLUGIN_CACHE_DIR, tflint's plugin in $TFLINT_PLUGIN_DIR (CI caches both). Terraform and
# tflint are pinned Docker images. Reports go to $GITHUB_STEP_SUMMARY and the log.
set -uo pipefail

TERRAFORM="hashicorp/terraform:1.17.3@sha256:6d6999dfef9c3b8c2e2b34bd13cd8c5f856b17565933d505c62add4893891a0f"
TFLINT="ghcr.io/terraform-linters/tflint:v0.66.0@sha256:65b9944a9274c4989492c1d79998c2801664bf8a55fddb4bd3a9e6d73a006ddc"

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
SUMMARY="${GITHUB_STEP_SUMMARY:-}"
CACHE="${TF_PLUGIN_CACHE_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/terraform-plugins}"
TFLINT_CACHE="${TFLINT_PLUGIN_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/tflint-plugins}"
PLAN_DIR="${PLAN_DIR:-$ROOT/build/terraform-plans}"
mkdir -p "$CACHE" "$TFLINT_CACHE" "$PLAN_DIR"
rm -f "$PLAN_DIR"/*.json   # only this run's plans are checked and uploaded

host_path() { if command -v cygpath >/dev/null 2>&1; then cygpath -w "$1"; else printf '%s' "$1"; fi; }
say() { printf '%s\n' "$@"; if [ -n "$SUMMARY" ]; then printf '%s\n' "$@" >>"$SUMMARY"; fi; }
report() {  # report <title> <exit code> <output>
  local mark="✅"
  if [ "$2" != 0 ]; then mark="❌"; failed+=("$1"); fi
  say "### Terraform: $1 $mark" "" '```' "$(printf '%s' "$3" | tail -40)" '```' ""
}

[ -d "$ROOT/deploy/terraform" ] || { echo "No deploy/terraform: nothing to check."; exit 0; }
failed=()

# A copy of the tree: configuration, tfvars, lock files and the tflint config; no .terraform, no state.
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
(cd "$ROOT/deploy/terraform" && find . -name .terraform -prune -o -type f \
  \( -name '*.tf' -o -name '*.tfvars' -o -name '*.json' -o -name '.terraform.lock.hcl' -o -name '.tflint.hcl' \
     -o -name '*.tftest.hcl' \) \
  ! -name 'localstack_providers_override.tf' -print | while read -r f; do
    mkdir -p "$work/$(dirname "$f")"; cp "$f" "$work/$f"
  done)
W="$(host_path "$work")"
tf() {  # tf <env> <terraform args>...
  local env="$1"; shift
  MSYS_NO_PATHCONV=1 docker run --rm -v "$W:/w" -v "$(host_path "$CACHE"):/plugins" -w "/w/envs/$env" \
    -e TF_PLUGIN_CACHE_DIR=/plugins -e TF_IN_AUTOMATION=1 -e AWS_ACCESS_KEY_ID=test -e AWS_SECRET_ACCESS_KEY=test \
    "$TERRAFORM" "$@"
}

out="$(MSYS_NO_PATHCONV=1 docker run --rm -v "$W:/w" -w /w "$TERRAFORM" fmt -check -recursive -diff 2>&1)"
status=$?
report "fmt" "$status" "${out:-All files formatted.}"

py=python3
"$py" -c "import sys" 2>/dev/null || py=python
out="$("$py" "$ROOT/deploy/ci/terraform-rules.py" "$work" 2>&1)"
report "rules (data sources, tfvars)" "$?" "$out"

# Module tests (terraform test, a mock provider, offline). A module has no lock file of its own: it gets envs/aws's
# entry for the AWS provider, so the test runs on exactly the version and checksums envs/aws uses.
for test_file in "$work"/modules/*/*.tftest.hcl; do
  [ -e "$test_file" ] || continue
  module="$(basename "$(dirname "$test_file")")"
  [ -f "$work/modules/$module/.terraform.lock.hcl" ] && continue   # one run per module, however many test files
  awk '/^provider "registry.terraform.io\/hashicorp\/aws"/{p=1} p{print} p&&/^}/{p=0}' \
    "$work/envs/aws/.terraform.lock.hcl" >"$work/modules/$module/.terraform.lock.hcl"
  tfm() { MSYS_NO_PATHCONV=1 docker run --rm -v "$W:/w" -v "$(host_path "$CACHE"):/plugins" -w "/w/modules/$module" \
    -e TF_PLUGIN_CACHE_DIR=/plugins -e TF_IN_AUTOMATION=1 "$TERRAFORM" "$@"; }
  out="$(tfm init -backend=false -input=false -no-color -lockfile=readonly 2>&1)"
  status=$?
  if [ "$status" = 0 ]; then out="$(tfm test -no-color 2>&1)"; status=$?; fi
  report "test modules/$module" "$status" "$out"
done

for dir in "$work"/envs/*/; do
  env="$(basename "$dir")"
  # -lockfile=readonly: the committed lock file decides the provider versions and checksums.
  out="$(tf "$env" init -backend=false -input=false -no-color -lockfile=readonly 2>&1)"
  status=$?
  if [ "$status" = 0 ]; then out="$(tf "$env" validate -no-color 2>&1)"; status=$?; fi
  report "validate envs/$env" "$status" "$out"
  [ "$status" = 0 ] && [ -f "$dir/ci.tfvars" ] || continue

  out="$(MSYS_NO_PATHCONV=1 docker run --rm -v "$W:/w" -v "$(host_path "$TFLINT_CACHE"):/plugins" \
    -e TFLINT_PLUGIN_DIR=/plugins -e GITHUB_TOKEN="${GITHUB_TOKEN:-}" --entrypoint sh "$TFLINT" -c \
    "tflint --config=/w/.tflint.hcl --init >/dev/null && tflint --config=/w/.tflint.hcl --chdir=/w/envs/$env \
     --var-file=ci.tfvars --format=compact" 2>&1)"
  status=$?
  report "tflint envs/$env" "$status" "${out:-No issues.}"

  # The offline plan: fake credentials, no refresh, the provider skips every AWS call (offline_plan = true).
  # A plan needs an initialised backend; in this copy only, a local backend replaces the S3 one (its bucket needs
  # the real account id). The committed backend "s3" block is not changed.
  printf 'terraform {
  backend "local" {}
}
' >"$dir/ci_backend_override.tf"
  out="$(tf "$env" init -reconfigure -input=false -no-color -lockfile=readonly 2>&1)" || {
    report "offline plan envs/$env" 1 "$out"; continue; }
  out="$(tf "$env" plan -refresh=false -input=false -no-color -lock=false -var-file=ci.tfvars -out=plan.bin 2>&1)"
  status=$?
  if [ "$status" = 0 ]; then
    if tf "$env" show -json plan.bin >"$PLAN_DIR/$env.json" 2>"$work/show.err"; then
      out="$(printf '%s' "$out" | grep -E '^(Plan:|No changes)' || true) → $(basename "$PLAN_DIR")/$env.json"
    else
      status=1; out="$(cat "$work/show.err")"
    fi
  fi
  report "offline plan envs/$env" "$status" "$out"
done

# The plans' counts and checks (stateful replaces; for envs/aws the expected resources, IAM, Redis, media, web).
plans=("$PLAN_DIR"/*.json)
if [ -e "${plans[0]}" ]; then
  out="$("$py" "$ROOT/deploy/ci/plan-summary.py" ${SUMMARY:+--summary "$SUMMARY"} "${plans[@]}" 2>&1)"
  report "plan checks" "$?" "$out"
fi

if [ ${#failed[@]} -gt 0 ]; then
  echo "Terraform check failed: ${failed[*]}" >&2
  exit 1
fi
echo "Terraform check passed."
