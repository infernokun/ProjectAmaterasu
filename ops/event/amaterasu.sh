#!/usr/bin/env bash
# Installs, upgrades and checks Amaterasu on an offline event laptop from a bundle made with
# make-bundle.sh. Never pulls an image. See ops/event/README.md.
#
#   amaterasu.sh install BUNDLE [--dir DIR] [--address IP] [--admin-address IP] [--hostname NAME]
#                               [--admin-hostname NAME] [--tls] [--dns]
#   amaterasu.sh upgrade BUNDLE [--dir DIR]
#   amaterasu.sh status|backup-now|tls-root|reset-admin-password [--dir DIR]
#
# BUNDLE is amaterasu-<sha>.tar.gz, checked against its .sha256 when that is next to it. DIR (default
# ~/amaterasu, or AMATERASU_DIR) holds .env, backups/ and deploys.log. Never prints .env's secrets,
# except reset-admin-password, which prints the new admin password it sets, once.
set -euo pipefail
umask 027

DIR=${AMATERASU_DIR:-$HOME/amaterasu}
LAB_WAIT_SECONDS=${LAB_WAIT_SECONDS:-900}
SKIP_LAB_CHECK=${SKIP_LAB_CHECK:-false}

die() { echo "amaterasu: $*" >&2; exit 1; }
usage() { sed -n '2,12p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit "${1:-0}"; }

CMD=${1:-}
[ -n "$CMD" ] || usage 1
shift
BUNDLE='' ADDRESS='' ADMIN_ADDRESS='' HOSTNAME_='' ADMIN_HOSTNAME='' PROFILES=()
while [ $# -gt 0 ]; do
  case $1 in
    --dir) DIR=${2:?--dir needs a path}; shift ;;
    --address) ADDRESS=${2:?}; shift ;;
    --admin-address) ADMIN_ADDRESS=${2:?}; shift ;;
    --hostname) HOSTNAME_=${2:?}; shift ;;
    --admin-hostname) ADMIN_HOSTNAME=${2:?}; shift ;;
    --tls) PROFILES+=(tls) ;;
    --dns) PROFILES+=(dns) ;;
    -h|--help) usage ;;
    -*) die "unknown option $1" ;;
    *) [ -z "$BUNDLE" ] || die "one bundle only"; BUNDLE=$1 ;;
  esac
  shift
done
[ "$CMD" != install ] || mkdir -p "$DIR"
[ ! -d "$DIR" ] || DIR=$(cd "$DIR" && pwd)

compose() { docker compose --project-directory "$DIR" "$@"; }
# Non-secret keys only
get_env() { sed -n "s/^$1=//p" "$DIR/.env" | tail -n 1; }
# Rewrites .env in place (keeps owner and mode); the value goes through the environment, not argv
set_env() {
  local tmp
  tmp=$(mktemp "$DIR/.env.XXXXXX")
  K=$1 V=$2 awk 'BEGIN { k = ENVIRON["K"]; v = ENVIRON["V"] }
    index($0, k "=") == 1 { if (!done) print k "=" v; done = 1; next }
    { print }
    END { if (!done) print k "=" v }' "$DIR/.env" > "$tmp"
  cat "$tmp" > "$DIR/.env"
  rm -f "$tmp"
}

# Checks the bundle, unpacks all but images.tar into SRC and reads VERSION
open_bundle() {
  [ -n "$BUNDLE" ] || die "which bundle? e.g. $0 $CMD /media/usb/amaterasu-1a2b3c4.tar.gz"
  [ -f "$BUNDLE" ] || die "$BUNDLE not found"
  BUNDLE=$(cd "$(dirname "$BUNDLE")" && pwd)/$(basename "$BUNDLE")
  if [ -f "$BUNDLE.sha256" ]; then
    (cd "$(dirname "$BUNDLE")" && sha256sum --quiet -c "$(basename "$BUNDLE").sha256") \
      || die "$BUNDLE does not match its .sha256; copy it again"
    echo "checksum ok"
  else
    echo "warning: no $(basename "$BUNDLE").sha256 next to the bundle; not verified"
  fi
  WORK=$(mktemp -d)
  trap 'rm -rf "$WORK"' EXIT
  tar -C "$WORK" -xzf "$BUNDLE" --exclude='*/images.tar' || die "cannot read $BUNDLE"
  local v
  v=$(find "$WORK" -mindepth 2 -maxdepth 2 -name VERSION | head -n 1)
  [ -n "$v" ] || die "$BUNDLE has no VERSION; not a make-bundle.sh bundle"
  SRC=$(dirname "$v")
  REGISTRY_=$(sed -n 's/^REGISTRY=//p' "$v") NAMESPACE_=$(sed -n 's/^NAMESPACE=//p' "$v") TAG=$(sed -n 's/^TAG=//p' "$v")
  [[ $TAG =~ ^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$ ]] || die "bad TAG in VERSION"
  [[ $REGISTRY_/$NAMESPACE_ =~ ^[A-Za-z0-9._:-]+/[a-z0-9._/-]+$ ]] || die "bad REGISTRY/NAMESPACE in VERSION"
}

# Shell values beat .env, so these resolve the bundle's images before .env is switched
bundle_compose() {
  REGISTRY=$REGISTRY_ NAMESPACE=$NAMESPACE_ TAG=$TAG docker compose --project-directory "$DIR" -f "$SRC/docker-compose.yml" "$@"
}

need_tools() {
  docker compose version >/dev/null 2>&1 || die "needs Docker with the compose plugin"
  docker info >/dev/null 2>&1 || die "cannot reach the Docker daemon (are you in the docker group?)"
  command -v openssl >/dev/null || die "needs openssl"
}

# Compose file, .env.example and ops/ from the bundle, so they match its images
copy_files() {
  cp "$SRC/docker-compose.yml" "$SRC/.env.example" "$SRC/VERSION" "$DIR/"
  # Into a new folder, then swapped in: upgrade usually runs from $DIR/ops/event/amaterasu.sh itself, and bash
  # reads a script as it goes, so rewriting that file in place breaks the rest of the run
  rm -rf "$DIR/ops.new" "$DIR/ops.old"
  cp -R "$SRC/ops" "$DIR/ops.new"
  [ ! -d "$DIR/ops" ] || mv "$DIR/ops" "$DIR/ops.old"
  mv "$DIR/ops.new" "$DIR/ops"
  rm -rf "$DIR/ops.old"
}

new_env() {
  [ -f "$DIR/docker-compose.yml" ] || die "$DIR has no docker-compose.yml"
  (umask 077 && cp "$DIR/.env.example" "$DIR/.env")
  chmod 600 "$DIR/.env"
  set_image
  set_env POSTGRES_PASSWORD "$(openssl rand -hex 24)"
  set_env REDIS_PASSWORD "$(openssl rand -hex 24)"
  set_env ENCRYPTION_KEY "$(openssl rand -hex 32)"
  set_env ADMIN_PASSWORD ""
  local sites=()
  [ -z "$ADDRESS" ] || { set_env EVENT_ADDRESS "$ADDRESS"; sites+=("$ADDRESS"); }
  [ -z "$ADMIN_ADDRESS" ] || sites+=("$ADMIN_ADDRESS")
  [ -z "$ADMIN_ADDRESS" ] || set_env ADMIN_ADDRESS "$ADMIN_ADDRESS"
  [ -z "$HOSTNAME_" ] || { set_env EVENT_HOSTNAME "$HOSTNAME_"; sites+=("$HOSTNAME_"); }
  [ -z "$ADMIN_HOSTNAME" ] || { set_env ADMIN_HOSTNAME "$ADMIN_HOSTNAME"; sites+=("$ADMIN_HOSTNAME"); }
  if [ ${#sites[@]} -gt 0 ]; then
    local joined
    joined=$(IFS=,; echo "${sites[*]}")
    set_env TLS_SITES "${joined//,/, }"
  fi
  if [ ${#PROFILES[@]} -gt 0 ]; then
    set_env COMPOSE_PROFILES "$(IFS=,; echo "${PROFILES[*]}")"
  fi
  # Without tls, players use plain http on port 80
  if [[ " ${PROFILES[*]} " != *" tls "* ]]; then set_env WEB_PORT 80; fi
  if [[ " ${PROFILES[*]} " == *" dns "* ]]; then
    [ -n "$ADDRESS" ] || die "--dns needs --address (the player address port 53 binds to)"
    set_env DNS_BIND "$ADDRESS"
  fi
  echo "created $DIR/.env (mode 600) with generated database, Redis and encryption secrets"
}

set_image() {
  set_env REGISTRY "$REGISTRY_"
  set_env NAMESPACE "$NAMESPACE_"
  set_env TAG "$TAG"
}

# Streams images.tar out of the bundle (no second copy on disk), then checks that every image the
# active profiles need is here, since nothing is ever pulled
load_images() {
  echo "loading images from $(basename "$BUNDLE")"
  tar -xzOf "$BUNDLE" "$(basename "$SRC")/images.tar" | docker load | sed 's/^/  /' \
    || die "could not load the images from $BUNDLE"
  local missing=() i
  while read -r i; do
    docker image inspect "$i" >/dev/null 2>&1 || missing+=("$i")
  done < <(bundle_compose config --images)
  [ ${#missing[@]} -eq 0 ] || die "not in the bundle or on this laptop: ${missing[*]}"
}

db_running() { [ -n "$(compose ps -q --status running amaterasu-db 2>/dev/null)" ]; }
psql_() { compose exec -T amaterasu-db sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -XAtq -v ON_ERROR_STOP=1'; }

# Same check as ci/deploy.sh: an open lab action, a VM whose guest agent has not answered, a running or
# paused lab, an open session, or a stopped lab still tearing down its copies
busy() {
  psql_ <<'SQL' || return 1
select 'a transaction open for ' || date_trunc('second', now() - xact_start)
  from pg_stat_activity
 where datname = current_database() and backend_type = 'client backend'
   and pid <> pg_backend_pid() and state <> 'idle' and xact_start < now() - interval '10 seconds'
union all
select 'lab tracker ' || t.id || ': VM ' || (vm->>'vmid') || ' is waiting for its guest agent'
  from lab_tracker t
 cross join json_array_elements(coalesce(nullif(t.vms, ''), '[]')::json) vm
 where t.lab_status in ('ACTIVE', 'DEGRADED', 'ACTIVE_FAILED', 'FAILED_ACTIVE')
   and vm->>'status' = 'running' and vm->>'guestAgent' = 'true' and vm->>'ready' = 'false';
SQL
  # Labs' run state; skipped on a database from before lab sessions, which has no such columns
  psql_ 2>/dev/null <<'SQL' || true
select 'lab "' || r.name || '" is ' || lower(r.lab_state)
  from room r
 where r.lab_state in ('RUNNING', 'PAUSED')
union all
select 'lab "' || coalesce(r.name, s.room_id) || '" has an open session'
  from lab_session s
  left join room r on r.id = s.room_id
 where s.ended_at is null
union all
select 'lab "' || r.name || '" is still stopping its copies'
  from room r
 where r.lab_state = 'STOPPED'
   and exists (select 1 from lab_tracker t
                where t.room_id = r.id and t.lab_status in ('ACTIVE', 'DEGRADED', 'PAUSED'));
SQL
}

wait_for_labs() {
  if [ "$SKIP_LAB_CHECK" = true ]; then echo "SKIP_LAB_CHECK=true: not waiting for starting labs"; return; fi
  local deadline=$((SECONDS + LAB_WAIT_SECONDS)) clean=0 found
  while :; do
    found=$(busy) || die "could not ask the database whether a lab is starting; not upgrading"
    if [ -z "$found" ]; then
      clean=$((clean + 1))
      [ $clean -ge 2 ] && break
    else
      clean=0
      echo "waiting, a lab is busy: $found"
    fi
    [ $SECONDS -lt $deadline ] || die "a lab was still busy after ${LAB_WAIT_SECONDS}s; not upgrading"
    sleep 15
  done
  echo "no lab is starting"
}

# pg_dump -Fc into backups/, checked with pg_restore -l; prints the path. No dump, non-zero.
dump_db() {
  local name=$1 dump
  mkdir -p "$DIR/backups"
  dump=$DIR/backups/$name.dump
  [ ! -e "$dump" ] || dump=$DIR/backups/$name-$(date -u +%Y%m%dT%H%M%SZ).dump
  if ! compose exec -T amaterasu-db sh -c 'pg_dump -U "$POSTGRES_USER" -Fc "$POSTGRES_DB"' > "$dump.part" \
    || [ ! -s "$dump.part" ] \
    || ! compose exec -T amaterasu-db pg_restore -l < "$dump.part" > /dev/null; then
    rm -f "$dump.part"
    return 1
  fi
  mv "$dump.part" "$dump"
  echo "$dump"
}

wait_healthy() {
  local status=0 s cid h
  for s in "$@"; do
    cid=$(compose ps -q "$s")
    h=missing
    for _ in $(seq 1 60); do
      [ -n "$cid" ] || break
      h=$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$cid")
      { [ "$h" = healthy ] || [ "$h" = running ]; } && break
      sleep 5
    done
    echo "$s: $h"
    { [ "$h" = healthy ] || [ "$h" = running ]; } || status=1
  done
  return $status
}

# Waits for the API's start to log that it created the admin or applied ADMIN_PASSWORD. Its health check
# answers before startup runners finish, so healthy alone does not mean the password is in place.
# Matches fixed text only, so no log line is printed.
admin_password_applied() {
  local cid found
  cid=$(compose ps -q amaterasu-rest)
  [ -n "$cid" ] || return 1
  for _ in $(seq 1 60); do
    found=$(grep -m 1 -o -e 'set from ADMIN_PASSWORD' -e 'Created admin account' -e 'ADMIN_PASSWORD not applied' \
      < <(docker logs "$cid" 2>&1)) || true
    case $found in
      'ADMIN_PASSWORD not applied') return 1 ;;
      ?*) echo "$found"; return 0 ;;
    esac
    sleep 2
  done
  return 1
}

app_services() { compose config --services | grep -vx -e amaterasu-db -e amaterasu-redis; }

where() {
  local port sites
  if [[ ",$(get_env COMPOSE_PROFILES)," == *,tls,* ]]; then
    sites=$(get_env TLS_SITES); port=$(get_env TLS_HTTPS_PORT)
    [ "$port" != 443 ] || port=''
    echo "web: https://${sites//, / https://}${port:+ (port $port)}"
  else
    echo "web: http://<this laptop's address>:$(get_env WEB_PORT)"
  fi
}

case $CMD in
  install)
    need_tools; open_bundle
    if [ -f "$DIR/.env" ]; then
      cur=$(get_env TAG)
      [ "$cur" = "$TAG" ] || die "$DIR is already installed at $cur; use: $0 upgrade $BUNDLE --dir $DIR"
      echo "keeping the existing $DIR/.env"
      copy_files
    else
      copy_files
      new_env
    fi
    load_images
    compose up -d --pull never
    wait_healthy amaterasu-rest amaterasu-web || die "not healthy; see: docker compose --project-directory $DIR logs amaterasu-rest"
    echo "$(date -u +%FT%TZ) install $TAG" >> "$DIR/deploys.log"
    where
    cat <<EOF
Admin login: amaterasu_admin. Unless ADMIN_PASSWORD was set, its password was generated on the
first start and is in the API log once:
  docker compose --project-directory $DIR logs amaterasu-rest | grep "generated password"
Lost it? $0 reset-admin-password --dir $DIR
EOF
    ;;

  upgrade)
    need_tools
    [ -f "$DIR/.env" ] || die "$DIR/.env not found; run install first"
    [ "$(grep -c '^TAG=' "$DIR/.env")" = 1 ] || die ".env needs exactly one TAG= line"
    db_running || die "amaterasu-db is not running in $DIR; start it (docker compose --project-directory $DIR up -d) so it can be dumped"
    open_bundle
    PREV=$(get_env TAG)
    echo "upgrading $DIR from $PREV to $TAG"
    load_images
    wait_for_labs
    # Rollback needs the dump, so no dump, no upgrade
    dump=$(dump_db "amaterasu-before-$TAG") || die "pg_dump failed; not upgrading"
    echo "dump: $dump ($(stat -c %s "$dump") bytes)"
    copy_files
    set_image
    grep -qx "TAG=$TAG" "$DIR/.env" || die "TAG was not set"
    compose up -d --pull never
    echo "$(date -u +%FT%TZ) $PREV -> $TAG (event upgrade)" >> "$DIR/deploys.log"
    mapfile -t roll < <(app_services)
    if ! wait_healthy "${roll[@]}"; then
      die "unhealthy after upgrade. Roll back: set TAG=$PREV in $DIR/.env, docker compose --project-directory $DIR up -d, and restore $dump if the API changed the schema"
    fi
    where
    ;;

  status)
    [ -f "$DIR/.env" ] || die "$DIR/.env not found; run install first"
    echo "dir: $DIR  tag: $(get_env TAG)  profiles: $(get_env COMPOSE_PROFILES)"
    compose ps --format 'table {{.Service}}\t{{.Image}}\t{{.Status}}'
    where
    echo "newest dumps:"
    find "$DIR/backups" -maxdepth 1 -name '*.dump' -printf '%T@ %p\n' 2>/dev/null | sort -rn | head -n 3 | cut -d' ' -f2- | sed 's/^/  /' || true
    [ ! -f "$DIR/deploys.log" ] || { echo "last deploys:"; tail -n 3 "$DIR/deploys.log" | sed 's/^/  /'; }
    ;;

  backup-now)
    [ -f "$DIR/.env" ] || die "$DIR/.env not found; run install first"
    db_running || die "amaterasu-db is not running"
    dump=$(dump_db "amaterasu-manual-$(date -u +%Y%m%dT%H%M%SZ)") || die "pg_dump failed"
    echo "dump: $dump ($(stat -c %s "$dump") bytes)"
    ;;

  tls-root)
    [ -f "$DIR/.env" ] || die "$DIR/.env not found; run install first"
    out=$DIR/amaterasu-root.crt
    compose cp amaterasu-tls:/data/caddy/pki/authorities/local/root.crt "$out" >/dev/null 2>&1 \
      || die "no root certificate yet; is the tls profile running? (COMPOSE_PROFILES=tls in .env)"
    chmod 644 "$out"
    echo "Caddy root certificate: $out"
    openssl x509 -in "$out" -noout -subject -enddate -fingerprint -sha256
    ;;

  reset-admin-password)
    # A value in this shell would beat .env
    unset ADMIN_PASSWORD
    need_tools
    [ -f "$DIR/.env" ] || die "$DIR/.env not found; run install first"
    db_running || die "amaterasu-db is not running in $DIR; start it (docker compose --project-directory $DIR up -d)"
    # 18 bytes is 24 base64 characters with no padding; - and _ keep it plain in .env
    pw=$(openssl rand -base64 18 | tr '+/' '-_')
    [[ $pw =~ ^[A-Za-z0-9_-]{24}$ ]] || die "could not generate a password"
    set_env ADMIN_PASSWORD "$pw"
    compose up -d --pull never --no-deps --force-recreate amaterasu-rest
    wait_healthy amaterasu-rest || die "the API is not healthy; see: docker compose --project-directory $DIR logs amaterasu-rest"
    applied=$(admin_password_applied) \
      || die "the API did not apply ADMIN_PASSWORD; see: docker compose --project-directory $DIR logs amaterasu-rest"
    # The one place this script prints a secret: the operator asked for it
    printf '\nNew password for amaterasu_admin (shown once):\n\n  %s\n\n' "$pw"
    if [ "$applied" = 'set from ADMIN_PASSWORD' ]; then echo "Its existing sessions were signed out."; fi
    cat <<EOF
It is also kept in $DIR/.env as ADMIN_PASSWORD, and .env wins on every start of the API: a password
changed in the UI is overwritten at the next start while ADMIN_PASSWORD is set there.
EOF
    ;;

  -h|--help|help) usage ;;
  *) usage 1 ;;
esac
