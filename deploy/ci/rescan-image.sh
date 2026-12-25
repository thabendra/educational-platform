#!/usr/bin/env bash
# Weekly rescan of one service's deployable image (PLT-09, NFR-SE-11): main-green, the digest the smoke stage
# passed and rollback.yml goes back from, scanned again with today's Trivy database. New CVEs appear every day,
# so an image that passed its scan when it was built can fail here; same rules and .trivyignore as the image job.
# A service without main-green yet (never through the smoke stage) is skipped, not failed.
#
#   deploy/ci/rescan-image.sh <service> <image, e.g. ghcr.io/owner/sparta-hello>
# Needs docker login to the image's registry.
set -u
service="${1:-}" image="${2:-}"
[[ "$service" =~ ^[a-z][a-z0-9-]*$ ]] && [ -n "$image" ] || { echo "usage: $0 <service> <image>" >&2; exit 2; }
SUMMARY="${GITHUB_STEP_SUMMARY:-/dev/null}"

rc=0; out="$(docker pull --quiet "$image:main-green" 2>&1)" || rc=$?
if [ "$rc" != 0 ]; then
  case "$out" in
    *"not found"*|*"manifest unknown"*)
      echo "$service has no main-green image yet: nothing to rescan"
      printf '### Weekly image rescan: %s\n\n%s has no main-green image yet (never through the smoke stage): skipped.\n\n' \
        "$service" "\`$image\`" >>"$SUMMARY"
      exit 0 ;;
    *) echo "$out" >&2; echo "could not pull $image:main-green" >&2; exit 1 ;;
  esac
fi
digest="$(docker image inspect --format '{{range .RepoDigests}}{{println .}}{{end}}' "$image:main-green" \
  | grep -F "$image@" | sed -n 's/.*@\(sha256:[0-9a-f]\{64\}\)$/\1/p' | head -n 1)"
[ -n "$digest" ] || { echo "$image:main-green has no digest after the pull" >&2; exit 1; }
echo "$service main-green is $digest"
printf '%s main-green: `%s`\n\n' "$service" "$digest" >>"$SUMMARY"
exec bash "$(dirname "$0")/security-scan.sh" image "$service main-green" "$image:main-green"
