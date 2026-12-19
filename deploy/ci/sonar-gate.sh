#!/usr/bin/env bash
# SonarQube Community as a temporary server inside the CI job (PLT-09, NFR-MA-11, decision A-33).
#
#   deploy/ci/sonar-gate.sh start                    start the server in the background (docker, localhost only)
#   deploy/ci/sonar-gate.sh scan <gradle-task> <key>  wait for it, set a random admin password for this run, make a
#                                                     token, run the scan, then fail on any open BLOCKER or HIGH issue,
#                                                     any security issue of MEDIUM or higher, or a HIGH-probability
#                                                     security hotspot (deploy/ci/sonar-report.py); the list goes to the job
#                                                     summary ($GITHUB_STEP_SUMMARY, else stdout)
#   deploy/ci/sonar-gate.sh stop
#
# e.g.  deploy/ci/sonar-gate.sh scan :services:hello:sonar sparta-hello
#       deploy/ci/sonar-gate.sh scan :libs:sonar sparta-libs
# The server keeps no history, so every run analyses all the code and the check covers every open issue, not only
# new code. Needs docker, curl and python3. Run the module's check first: the scan reads build/classes and JaCoCo.
set -euo pipefail

IMAGE="sonarqube:26.12.0.136340-community@sha256:823d10b1fb7b1524c9abd339f13caefbe52a5d1e26f5b3d436099b0aa7e941dc"
NAME="sparta-sonar"
URL="http://127.0.0.1:9000"
SUMMARY="${GITHUB_STEP_SUMMARY:-}"   # empty: reports go to the console

start() {
  docker rm -f "$NAME" >/dev/null 2>&1 || true
  # Only on the runner's loopback; ES bootstrap checks off, so no host kernel setting (vm.max_map_count) is needed.
  docker run -d --name "$NAME" -p 127.0.0.1:9000:9000 -e SONAR_ES_BOOTSTRAP_CHECKS_DISABLE=true "$IMAGE" >/dev/null
  echo "SonarQube starting ($IMAGE)"
}

wait_up() {
  local status="" limit="${SONAR_START_TIMEOUT:-300}"   # seconds; usually 1-2 minutes on a GitHub runner
  for _ in $(seq 1 $((limit / 2))); do
    status=$(curl -fs "$URL/api/system/status" | python3 -c 'import sys,json; print(json.load(sys.stdin)["status"])' \
      2>/dev/null || true)
    [ "$status" = "UP" ] && return 0
    sleep 2
  done
  echo "SonarQube is not UP after $limit s (status: ${status:-none})" >&2
  docker logs --tail 50 "$NAME" >&2 || true
  return 1
}

api() {  # api <GET|POST> <path> [curl args]: the body on stdout; on an HTTP error the path, status and body on stderr
  local method="$1" path="$2" out code
  shift 2
  out=$(mktemp)
  code=$(curl -s -o "$out" -w '%{http_code}' -X "$method" "$@" "$URL/$path") || code=000
  if [ "$code" = 000 ] || [ "$code" -ge 400 ]; then
    echo "SonarQube $method /$path: HTTP $code $(head -c 500 "$out")" >&2
    rm -f "$out"
    return 1
  fi
  cat "$out"
  rm -f "$out"
}

json() {  # json <python expression over d>   reads JSON from stdin
  python3 -c "import sys,json; d=json.load(sys.stdin); print($1)"
}

scan() {
  local task="$1" key="$2"
  docker inspect "$NAME" >/dev/null 2>&1 || start
  wait_up

  # A password for this run only (the image's default is admin/admin); upper, lower, digit and symbol for the policy.
  local password token
  password="Sp-$(head -c 18 /dev/urandom | od -An -tx1 | tr -d ' \n')-X9"
  [ -n "${GITHUB_ACTIONS:-}" ] && echo "::add-mask::$password"
  # Fails on a server already used by an earlier scan (its password is gone): run "stop" first.
  api POST api/users/change_password -u admin:admin \
    --data-urlencode "login=admin" --data-urlencode "previousPassword=admin" --data-urlencode "password=$password"
  token=$(api POST api/user_tokens/generate -u "admin:$password" \
    --data-urlencode "name=ci-$(date +%s)" --data-urlencode "type=GLOBAL_ANALYSIS_TOKEN" | json 'd["token"]')
  [ -n "${GITHUB_ACTIONS:-}" ] && echo "::add-mask::$token"

  # The scanner reads SONAR_HOST_URL and SONAR_TOKEN; qualitygate.wait also waits until the server has processed
  # the report, so the issue queries below see it.
  local gate=0
  # SONAR_GRADLE_ARGS: extra Gradle flags, e.g. --info to see what the scanner indexed.
  # shellcheck disable=SC2086
  SONAR_HOST_URL="$URL" SONAR_TOKEN="$token" ./gradlew --no-daemon "$task" ${SONAR_GRADLE_ARGS:-} \
    -Dsonar.qualitygate.wait=true -Dsonar.qualitygate.timeout=300 || gate=1

  # The answers go to files (SONAR_RAW_DIR keeps them for debugging); sonar-report.py decides what fails.
  local raw="${SONAR_RAW_DIR:-$(mktemp -d)}"
  mkdir -p "$raw"
  api GET api/issues/search -u "admin:$password" -G --data-urlencode "components=$key" \
    --data-urlencode "impactSeverities=BLOCKER,HIGH" --data-urlencode "issueStatuses=OPEN,CONFIRMED" \
    --data-urlencode "ps=500" >"$raw/issues-high.json"
  api GET api/issues/search -u "admin:$password" -G --data-urlencode "components=$key" \
    --data-urlencode "impactSoftwareQualities=SECURITY" --data-urlencode "impactSeverities=MEDIUM" \
    --data-urlencode "issueStatuses=OPEN,CONFIRMED" --data-urlencode "ps=500" >"$raw/issues-security.json"
  api GET api/hotspots/search -u "admin:$password" -G --data-urlencode "project=$key" \
    --data-urlencode "status=TO_REVIEW" --data-urlencode "ps=500" >"$raw/hotspots.json"
  api GET api/measures/component -u "admin:$password" -G --data-urlencode "component=$key" \
    --data-urlencode "metricKeys=files,ncloc,coverage" >"$raw/measures.json"

  local found=0
  python3 deploy/ci/sonar-report.py --key "$key" --gate "$gate" --hotspots "$raw/hotspots.json" \
    --measures "$raw/measures.json" ${SUMMARY:+--summary "$SUMMARY"} \
    "$raw/issues-high.json" "$raw/issues-security.json" || found=1
  [ -z "${SONAR_RAW_DIR:-}" ] && rm -rf "$raw"
  if [ "$gate" != 0 ] || [ "$found" != 0 ]; then
    exit 1
  fi
}

case "${1:-}" in
  start) start ;;
  scan) shift; [ $# -eq 2 ] || { echo "usage: $0 scan <gradle-task> <project-key>" >&2; exit 2; }; scan "$@" ;;
  stop) docker rm -f "$NAME" >/dev/null 2>&1 || true ;;
  *) echo "usage: $0 start | scan <gradle-task> <project-key> | stop" >&2; exit 2 ;;
esac
