#!/usr/bin/env bash
# A pull request changes developer code OR tests/, never both.
# Shared files (sparta-spec/, contracts/, .github/, docs, config) may go with either side.
# Usage: check-pr-side.sh <base-ref>     (reads the changed files from git)
#        check-pr-side.sh -              (reads the changed file list from stdin, for testing)
set -euo pipefail

if [[ "${1:-}" == "-" ]]; then
  files=$(cat)
else
  base="${1:?usage: check-pr-side.sh <base-ref>}"
  files=$(git diff --name-only "origin/${base}...HEAD")
fi

# Developer code: every <name>-service folder (including _template-service and hello-service), the
# frontend, and the root Gradle build of PLT-01 (build-logic/, libs/, deploy/, gradle/ and its files).
dev_re='^([a-z_][a-z0-9-]*-service|frontend|build-logic|libs|deploy|gradle)/|^(settings\.gradle\.kts|build\.gradle\.kts|gradle\.properties|gradlew|gradlew\.bat|\.dockerignore)$'
test_re='^tests/'

dev_files=$(grep -E "$dev_re" <<<"$files" || true)
test_files=$(grep -E "$test_re" <<<"$files" || true)

if [[ -n "$dev_files" && -n "$test_files" ]]; then
  echo "This pull request changes both developer code and tester code (tests/)."
  echo "Split it: one pull request for the code, one for the tests."
  echo
  echo "Developer files:"; sed 's/^/  /' <<<"$dev_files"
  echo "Tester files:";    sed 's/^/  /' <<<"$test_files"
  exit 1
fi

if [[ -n "$dev_files" ]]; then echo "OK: developer-only pull request."
elif [[ -n "$test_files" ]]; then echo "OK: tester-only pull request."
else echo "OK: shared files only."
fi
