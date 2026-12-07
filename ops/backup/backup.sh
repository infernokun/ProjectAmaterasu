#!/bin/sh
# The backup service (compose profile backup, postgres image): pg_dump -Fc every BACKUP_INTERVAL
# into /backups, keeping the newest BACKUP_KEEP, and a copy in BACKUP_COPY_DIR when it exists.
#   backup.sh [run|once|check]   check is the healthcheck: fails when the newest dump is too old
set -u
# Dumps hold password hashes and lab secrets
umask 077

DIR=/backups
PREFIX=amaterasu-auto-

log() { echo "$(date -u +%FT%TZ) $*"; }

# 90, 90s, 30m, 1h, 1d -> seconds
secs() {
  n=${1%[smhd]}
  case $n in '' | *[!0-9]*) echo "bad duration '$1'" >&2; return 1 ;; esac
  case $1 in
    *d) echo $((n * 86400)) ;;
    *h) echo $((n * 3600)) ;;
    *m) echo $((n * 60)) ;;
    *) echo "$n" ;;
  esac
}

INTERVAL=$(secs "${BACKUP_INTERVAL:-1h}") || exit 2
DELAY=$(secs "${BACKUP_DELAY:-30s}") || exit 2
KEEP=${BACKUP_KEEP:-48}
COPY=${BACKUP_COPY_DIR:-}
case $KEEP in '' | *[!0-9]* | 0) echo "BACKUP_KEEP must be a positive number" >&2; exit 2 ;; esac

newest() { find "$1" -maxdepth 1 -name "$PREFIX*.dump" -printf '%T@ %p\n' 2>/dev/null | sort -rn | head -n 1; }

# Only this service's own dumps; upgrade dumps in the same folder are never rotated
rotate() {
  find "$1" -maxdepth 1 -name "$PREFIX*.dump" -printf '%T@ %p\n' | sort -rn | tail -n +$((KEEP + 1)) \
    | cut -d' ' -f2- | while read -r f; do rm -f "$f" && log "removed $f"; done
}

copy() {
  [ -n "$COPY" ] || return 0
  if [ ! -d "$COPY" ] || [ ! -w "$COPY" ]; then
    log "WARNING: copy skipped, $COPY is missing or not writable (stick not plugged in?)"
    return 0
  fi
  if cp "$DIR/$1" "$COPY/.$1.part" && mv "$COPY/.$1.part" "$COPY/$1"; then
    chown "$(stat -c %u:%g "$COPY")" "$COPY/$1" 2>/dev/null || true
    log "copied to $COPY"
    rotate "$COPY"
  else
    rm -f "$COPY/.$1.part"
    log "WARNING: copy to $COPY failed"
  fi
}

# Dump to a hidden .part, check it lists, then rename: a failed run leaves no partial file
backup() {
  name=$PREFIX$(date -u +%Y%m%dT%H%M%SZ).dump
  part=$DIR/.$name.part
  start=$(date +%s)
  if err=$(pg_dump -Fc -f "$part" 2>&1) && [ -s "$part" ] && err=$(pg_restore -l "$part" 2>&1 >/dev/null); then
    mv "$part" "$DIR/$name"
    chown "$(stat -c %u:%g "$DIR")" "$DIR/$name" 2>/dev/null || true
    log "backup ok: $name ($(stat -c %s "$DIR/$name") bytes, $(($(date +%s) - start))s)"
    rotate "$DIR"
    copy "$name"
  else
    rm -f "$part"
    log "backup FAILED: $(printf '%s' "$err" | tail -n 3 | tr '\n' ' ')"
    return 1
  fi
}

case ${1:-run} in
  check)
    n=$(newest "$DIR")
    [ -n "$n" ] || { echo "no backup yet"; exit 1; }
    age=$(($(date +%s) - ${n%%.*}))
    echo "newest backup ${n#* } is ${age}s old"
    [ "$age" -le $((2 * INTERVAL + 60)) ]
    ;;
  once) backup ;;
  run)
    [ -d "$DIR" ] && [ -w "$DIR" ] || { log "$DIR is not a writable directory"; exit 2; }
    rm -f "$DIR"/."$PREFIX"*.part
    log "pg_dump of $PGDATABASE every ${INTERVAL}s into BACKUP_DIR, keeping $KEEP${COPY:+, copy to $COPY}"
    sleep "$DELAY"
    while :; do
      backup || true
      sleep "$INTERVAL"
    done
    ;;
  *) echo "usage: $0 [run|once|check]" >&2; exit 2 ;;
esac
