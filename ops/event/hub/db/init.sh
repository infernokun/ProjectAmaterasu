#!/bin/sh
# First start of hub-db only: one database and owner per service.
set -eu
for svc in nextcloud hedgedoc; do
  pw=$(printenv "$(echo "$svc" | tr a-z A-Z)_DB_PASSWORD")
  psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -v pw="$pw" <<SQL
CREATE ROLE $svc LOGIN PASSWORD :'pw';
CREATE DATABASE $svc OWNER $svc;
SQL
done
