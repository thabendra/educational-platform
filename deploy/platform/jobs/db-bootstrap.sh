#!/bin/sh
# The db-bootstrap Job (PLT-11, AWS): the 5 service databases and their 10 users on the RDS instances, with the same
# SQL as the local PostgreSQL (deploy/sql/bootstrap-databases.sql, PLT-02). Safe to run again.
#
# Inputs, as the Job mounts them (deploy/platform/jobs/db-bootstrap.yaml; install.sh writes both from Terraform):
#   $JOB_DIR/instances                 one line per RDS instance: <name> <host> <port> <database>,<database>...
#   $JOB_DIR/bootstrap-databases.sql   the shared SQL
#   $SECRETS_DIR/<instance>.master-username, <instance>.master-password   the RDS-managed master user
#   $SECRETS_DIR/<service>.app-password, <service>.migrator-password      from sparta/<service>/db
# Passwords go to psql through PGPASSWORD and psql variables, never on the output (psql --quiet, output dropped).
set -eu

JOB_DIR="${JOB_DIR:-/sparta/job}"
SECRETS_DIR="${SECRETS_DIR:-/sparta/secrets}"
WAIT_SECONDS="${WAIT_SECONDS:-120}"

fail() { echo "db-bootstrap: FAILED: $*" >&2; exit 1; }

# secret <name>: one mounted secret value (a file per key).
secret() {
  [ -s "$SECRETS_DIR/$1" ] || fail "secret $1 is missing from $SECRETS_DIR"
  cat "$SECRETS_DIR/$1"
}

[ -s "$JOB_DIR/instances" ] || fail "$JOB_DIR/instances is missing"
[ -s "$JOB_DIR/bootstrap-databases.sql" ] || fail "$JOB_DIR/bootstrap-databases.sql is missing"

done_any=false
while read -r instance host port databases; do
  case "$instance" in ''|'#'*) continue ;; esac
  [ -n "$databases" ] || fail "instance $instance: the line needs <name> <host> <port> <databases>"

  PGHOST="$host" PGPORT="$port" PGDATABASE=postgres
  PGUSER="$(secret "$instance.master-username")"
  PGPASSWORD="$(secret "$instance.master-password")"
  export PGHOST PGPORT PGDATABASE PGUSER PGPASSWORD

  # A new instance may still be starting.
  waited=0
  until pg_isready --quiet --timeout=5; do
    waited=$((waited + 5))
    [ "$waited" -lt "$WAIT_SECONDS" ] || fail "instance $instance ($host:$port) did not answer within ${WAIT_SECONDS}s"
    sleep 5
  done

  for svc in $(echo "$databases" | tr ',' ' '); do
    # Assignments, so a missing secret stops the script (set -e) instead of setting an empty password.
    app_password="$(secret "$svc.app-password")"
    migrator_password="$(secret "$svc.migrator-password")"
    PGOPTIONS="-c client_min_messages=warning" psql -v ON_ERROR_STOP=1 --quiet --no-psqlrc \
      -v svc="$svc" -v app_password="$app_password" -v migrator_password="$migrator_password" \
      -f "$JOB_DIR/bootstrap-databases.sql" >/dev/null \
      || fail "instance $instance: database $svc (psql exited with an error above)"
    echo "db-bootstrap: $instance: database $svc with users ${svc}_app and ${svc}_migrator is ready"
  done
  done_any=true
done <"$JOB_DIR/instances"

$done_any || fail "$JOB_DIR/instances lists no instance"
