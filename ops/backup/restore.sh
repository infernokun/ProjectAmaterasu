#!/usr/bin/env bash
# Restores a pg_dump -Fc file into the amaterasu-db service. See ops/backup/README.md.
#
#   ops/backup/restore.sh DUMP [--yes] [--dir DIR]   replace the database with DUMP
#   ops/backup/restore.sh --test DUMP [--dir DIR]    restore into a throwaway Postgres and count rows
#
# DIR is the compose project directory (default: the one holding this ops/ folder).
set -euo pipefail
umask 077

DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
YES=false TEST=false DUMP=''
die() { echo "restore: $*" >&2; exit 1; }
while [ $# -gt 0 ]; do
  case $1 in
    --yes|-y) YES=true ;;
    --test) TEST=true ;;
    --dir) DIR=${2:?--dir needs a path}; shift ;;
    -h|--help) sed -n '2,7p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    -*) die "unknown option $1" ;;
    *) [ -z "$DUMP" ] || die "one dump only"; DUMP=$1 ;;
  esac
  shift
done
[ -n "$DUMP" ] || die "which dump? e.g. $0 backups/amaterasu-auto-20261207T120000Z.dump"
[ -f "$DUMP" ] && [ -s "$DUMP" ] || die "$DUMP is not a non-empty file"
[ -f "$DIR/docker-compose.yml" ] || die "$DIR has no docker-compose.yml (use --dir)"

compose() { docker compose --project-directory "$DIR" "$@"; }
running() { [ -n "$(compose ps -q --status running "$1" 2>/dev/null)" ]; }

# Every table in public with its exact row count
COUNT_SQL="select table_name || ' ' || (xpath('/row/c/text()', query_to_xml(format('select count(*) as c from %I.%I', table_schema, table_name), false, true, '')))[1]::text
  from information_schema.tables where table_schema = 'public' and table_type = 'BASE TABLE' order by 1"

if $TEST; then
  image=$(compose config --images amaterasu-db)
  name=amaterasu-restore-test-$$
  trap 'docker rm -f "$name" >/dev/null 2>&1 || true' EXIT
  docker run -d --name "$name" -e POSTGRES_PASSWORD=restore-test -e POSTGRES_DB=amaterasu "$image" >/dev/null
  # Over TCP: the image's first-run init server listens on the socket only
  ready=false
  for _ in $(seq 1 60); do
    if docker exec "$name" pg_isready -h 127.0.0.1 -U postgres -q 2>/dev/null; then ready=true; break; fi
    sleep 1
  done
  $ready || die "test Postgres did not start"
  docker exec -i "$name" pg_restore --no-owner --no-acl --exit-on-error -U postgres -d amaterasu < "$DUMP" \
    || die "$DUMP did not restore cleanly into a fresh $image"
  echo "$DUMP restores into a fresh $image. Rows per table:"
  docker exec "$name" psql -U postgres -d amaterasu -XAtq -c "$COUNT_SQL" | sed 's/^/  /'
  exit 0
fi

running amaterasu-db || die "amaterasu-db is not running in $DIR"
compose exec -T amaterasu-db pg_restore -l < "$DUMP" > /dev/null || die "$DUMP is not a pg_dump -Fc file"

if ! $YES; then
  echo "This replaces the database in $DIR with $DUMP."
  echo "The API is stopped while it runs; everything since that dump is lost."
  read -r -p "Type 'restore' to go on: " answer
  [ "$answer" = restore ] || die "not restored"
fi

# Keep what is there now, in case this was the wrong dump
mkdir -p "$DIR/backups"
safety=$DIR/backups/amaterasu-before-restore-$(date -u +%Y%m%dT%H%M%SZ).dump
if compose exec -T amaterasu-db sh -c 'pg_dump -U "$POSTGRES_USER" -Fc "$POSTGRES_DB"' > "$safety.part" && [ -s "$safety.part" ]; then
  mv "$safety.part" "$safety"
  echo "current database saved to $safety"
else
  rm -f "$safety.part"
  echo "WARNING: could not dump the current database first; restoring anyway"
fi

stopped=()
for s in amaterasu-rest amaterasu-backup; do
  if running "$s"; then stopped+=("$s"); fi
done
[ ${#stopped[@]} -eq 0 ] || compose stop "${stopped[@]}"
# One transaction: a failed restore leaves the database as it was
if compose exec -T amaterasu-db sh -c \
  'pg_restore --clean --if-exists --no-owner --no-acl --single-transaction --exit-on-error -U "$POSTGRES_USER" -d "$POSTGRES_DB"' < "$DUMP"; then
  status=0
  echo "restored $DUMP"
else
  status=1
  echo "restore failed; the database is unchanged"
fi
[ ${#stopped[@]} -eq 0 ] || compose start "${stopped[@]}"
exit $status
