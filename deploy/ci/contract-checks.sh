#!/usr/bin/env bash
# Contract checks (PLT-09, NFR-CO-08, §7.1): every contract under contracts/ must still parse, and nothing in it may
# break a caller compared with the base (usually main). A breaking change must be a new version instead (.v2 event
# type, new proto package version, new GraphQL field next to the deprecated one); there is no override switch.
#
#   deploy/ci/contract-checks.sh <base-ref>        e.g. origin/main, or a commit id
#
#   proto/    buf build, buf breaking against the base (FILE rules)       a removed field, a reused number, ...
#   openapi/  oasdiff breaking per file (errors fail)                     a removed operation, a new required param
#   graphql/  graphql-inspector diff over the whole schema                 a removed field, a new required argument
#   asyncapi/ asyncapi-breaking.py (events, WebSocket, SSE messages)       a removed message or field, a new required one
#             events.yaml: AsyncAPI CLI validate (CON-01)
#             events.yaml -> deploy/terraform/modules/messaging/topology.json, equal to the committed one (PLT-12)
#   errors/   error-catalogue-breaking.py                                  a removed or renamed code
# Lint rules and generated files come with the contract specs (CON-02 buf.yaml, CON-03 the catalogue): they add
# their steps here. Every check runs even when one fails; reports go to $GITHUB_STEP_SUMMARY, else the console.
# Tools are Docker images pinned by digest (graphql-inspector: an exact npm version in a pinned Node image).
set -uo pipefail

BUF="bufbuild/buf:1.76.0@sha256:d81ef436d89faaffda2f5241ebccc9e4a5a9c3aed626a2dab1a54086b01487ed"
OASDIFF="tufin/oasdiff:v1.46.0@sha256:67581554d27e2ea46d16723da327be473d4d5480541f57dabb91fee8a7ae06cf"
NODE="node:22-alpine@sha256:83d923b3c7447fd998cbada9d918d67f64efc7375a104f4ce681f0e8cd496400"
GRAPHQL_INSPECTOR="@graphql-inspector/cli@8.0.1"
# The AsyncAPI CLI 6 needs Node 24 or later.
NODE24="node:24-alpine@sha256:deb5d6677935319519001805859a80efb24b45a7e9e291f574809f3b938eba6f"
ASYNCAPI_CLI="@asyncapi/cli@6.3.1"

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
SUMMARY="${GITHUB_STEP_SUMMARY:-}"   # empty: reports go to the console
BASE_REF="${1:-}"
[ -n "$BASE_REF" ] || { echo "usage: $0 <base-ref>" >&2; exit 2; }

host_path() { if command -v cygpath >/dev/null 2>&1; then cygpath -w "$1"; else printf '%s' "$1"; fi; }
say() { if [ -n "$SUMMARY" ]; then printf '%s\n' "$@" >>"$SUMMARY"; else printf '%s\n' "$@"; fi; }

# Both sides in one folder: base/ from git, head/ from the working tree.
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/base" "$work/head"
git -C "$ROOT" rev-parse --verify --quiet "$BASE_REF^{commit}" >/dev/null \
  || { echo "base $BASE_REF is not a commit here: fetch it first" >&2; exit 2; }
git -C "$ROOT" archive "$BASE_REF" contracts | tar -x -C "$work/base"
cp -r "$ROOT/contracts" "$work/head/"
W="$(host_path "$work")"
run() { MSYS_NO_PATHCONV=1 docker run --rm -v "$W:/w" -w /w "$@"; }

failed=()
section() {  # section <title> <exit code> <output>
  local title="$1" status="$2" output="$3" mark="✅"
  if [ "$status" != 0 ]; then mark="❌"; failed+=("$title"); fi
  say "### Contracts: $title $mark" "" '```' "$(printf '%s' "$output" | tail -40)" '```' ""
}

say "Compared with \`$BASE_REF\` ($(git -C "$ROOT" rev-parse --short "$BASE_REF"))." ""

# proto
out="$(run "$BUF" build head/contracts/proto 2>&1)"; status=$?
if [ "$status" = 0 ] && [ -d "$work/base/contracts/proto" ]; then
  out="$(run "$BUF" breaking head/contracts/proto --against base/contracts/proto 2>&1)"; status=$?
  [ "$status" = 0 ] && [ -z "$out" ] && out="No breaking change."
fi
section "proto (buf)" "$status" "$out"

# openapi: each file of the base must still be there and not broken
out=""; status=0
for base_file in "$work"/base/contracts/openapi/*.yaml; do
  [ -e "$base_file" ] || continue
  name="$(basename "$base_file")"
  if [ ! -f "$work/head/contracts/openapi/$name" ]; then
    out+="$name: removed (breaking)"$'\n'; status=1; continue
  fi
  one="$(run "$OASDIFF" breaking "base/contracts/openapi/$name" "head/contracts/openapi/$name" --fail-on ERR 2>&1)" \
    || status=1
  out+="$name: $one"$'\n'
done
section "openapi (oasdiff)" "$status" "${out:-No OpenAPI files on the base.}"

# graphql: one schema over all files
if compgen -G "$work/base/contracts/graphql/*.graphqls" >/dev/null; then
  # The tool's own exit code: 1 on a breaking change or a schema that doesn't parse. npm's warnings are dropped.
  out="$(run -e CI=true "$NODE" sh -c \
    "npx -y $GRAPHQL_INSPECTOR diff 'base/contracts/graphql/*.graphqls' 'head/contracts/graphql/*.graphqls' \
     >/tmp/out 2>&1; s=\$?; grep -v 'npm warn' /tmp/out; exit \$s" 2>&1)"; status=$?
else
  out="No GraphQL schema on the base."; status=0
fi
section "graphql (graphql-inspector)" "$status" "$out"

# The Python that has PyYAML (on some machines python3 and python are different installs).
py=python3
"$py" -c "import yaml" 2>/dev/null || py=python

# asyncapi: events, chat WebSocket, notification SSE
out="$("$py" "$ROOT/deploy/ci/asyncapi-breaking.py" --base "$work/base/contracts/asyncapi" \
  --head "$work/head/contracts/asyncapi" 2>&1)"; status=$?
section "asyncapi" "$status" "$out"

# events.yaml is a valid AsyncAPI document (CON-01 AC-1). Errors and warnings fail; information notes don't.
# npm's download is retried up to 3 times when it fails on the network (ECONNRESET); a validation error is not.
out="$(run -e CI=true -e NPM_CONFIG_UPDATE_NOTIFIER=false "$NODE24" sh -c \
  "for try in 1 2 3; do
     npx -y $ASYNCAPI_CLI validate head/contracts/asyncapi/events.yaml --fail-severity=warn >/tmp/out 2>&1; s=\$?
     grep -q 'npm error network' /tmp/out || break; sleep 5
   done; grep -v 'npm warn' /tmp/out; exit \$s" 2>&1)"; status=$?
section "events.yaml (AsyncAPI validate)" "$status" "$out"

# The queues Terraform creates (PLT-12): topology.json is what gen-messaging.py makes from events.yaml (AC-1), and no
# queue of the base's topology is gone unless x-retired-queues lists it (AC-9: a queue is deleted with its messages).
TOPOLOGY="deploy/terraform/modules/messaging/topology.json"
git -C "$ROOT" show "$BASE_REF:$TOPOLOGY" >"$work/base-topology.json" 2>/dev/null || rm -f "$work/base-topology.json"
out="$("$py" "$ROOT/deploy/ci/gen-messaging.py" --contract "$work/head/contracts/asyncapi/events.yaml" \
  --out "$work/topology.json" --previous "$work/base-topology.json" 2>&1)"; status=$?
if [ "$status" = 0 ]; then
  if diff -u "$ROOT/$TOPOLOGY" "$work/topology.json" >"$work/topology.diff" 2>&1; then
    out="$out"$'\n'"$TOPOLOGY is what gen-messaging.py makes."
  else
    status=1
    out="$TOPOLOGY differs from events.yaml: run python deploy/ci/gen-messaging.py and commit it."$'\n'"$(cat "$work/topology.diff")"
  fi
fi
section "messaging topology (gen-messaging.py)" "$status" "$out"

# errors
out="$("$py" "$ROOT/deploy/ci/error-catalogue-breaking.py" --base "$work/base/contracts/errors/error-catalogue.yaml" \
  --head "$work/head/contracts/errors/error-catalogue.yaml" 2>&1)"; status=$?
section "error catalogue" "$status" "$out"

if [ ${#failed[@]} -gt 0 ]; then
  echo "Contract checks failed: ${failed[*]}" >&2
  exit 1
fi
echo "Contract checks passed."
