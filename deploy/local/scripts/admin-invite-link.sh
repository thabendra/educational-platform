#!/usr/bin/env bash
# Prints the Super Admin's newest set-password link on the local cluster (ACC-21). The bootstrap Job never prints the
# link; its email lands in LocalStack SES, and this reads it back from LocalStack's sent-email list. Local only: on
# AWS the email goes to the owner's real inbox.
#
#   deploy/local/scripts/admin-invite-link.sh [<admin email>]     default: the bootstrap.adminEmail of values-local.yaml
#
# Open the link in the browser to set the password (ACC-15's page). A link works once, for
# account.vendor-invite.ttl-hours (48 h); a new deploy of Account sends a new one while the Super Admin is INVITED
# and the last link was used up or expired.
. "$(dirname "$0")/lib.sh"

values="$ROOT/services/account/chart/values-local.yaml"
email="${1:-$(sed -n 's/^ *adminEmail: *//p' "$values" | tr -d '"\r ' | head -1)}"
[ -n "$email" ] || fail "no admin email: give one, or set bootstrap.adminEmail in $values"
ses="${LOCALSTACK_URL:-http://localhost:4566}/_aws/ses"

all="$(curl -sS -m 10 "$ses")" || fail "LocalStack does not answer at $ses: is the local environment up (up.sh)?"
# The last message sent to the admin (Destination's "}" comes before the Body), its link after "#token=".
link="$(printf '%s' "$all" | tr -d '\n' \
  | grep -o "\"ToAddresses\": *\[\"$email\"\][^}]*}[^}]*#token=[A-Za-z0-9_-]*" \
  | grep -o 'https\{0,1\}://[^"\\ ]*#token=[A-Za-z0-9_-]*' | tail -1)" || true
[ -n "$link" ] || fail "no invite email to $email in LocalStack SES yet: deploy Account (deploy.sh account) and look at the Job: kubectl -n sparta logs job/account-bootstrap"
printf '%s\n' "$link"
