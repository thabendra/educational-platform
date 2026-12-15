#!/usr/bin/env bash
# First start of the local PostgreSQL (PLT-02 step 5): one database and two users per service.
# The official postgres image runs this from /docker-entrypoint-initdb.d when the data volume is new.
# Passwords come from the environment (deploy/local/.secrets.env), never from a file in git.
set -euo pipefail

services="${SPARTA_DATABASES:?SPARTA_DATABASES must list the databases, e.g. \"account video\"}"
sql=/sparta/sql/bootstrap-databases.sql

for svc in $services; do
  upper="$(echo "$svc" | tr '[:lower:]-' '[:upper:]_')"
  app_var="${upper}_DB_APP_PASSWORD"
  migrator_var="${upper}_DB_MIGRATOR_PASSWORD"
  : "${!app_var:?$app_var is missing from .secrets.env}"
  : "${!migrator_var:?$migrator_var is missing from .secrets.env}"

  PGOPTIONS="-c client_min_messages=warning" psql -v ON_ERROR_STOP=1 --quiet --username "$POSTGRES_USER" --dbname postgres \
    -v svc="$svc" -v app_password="${!app_var}" -v migrator_password="${!migrator_var}" \
    -f "$sql" >/dev/null
  echo "sparta: database $svc with users ${svc}_app and ${svc}_migrator is ready"
done
