#!/usr/bin/env bash
# Keeps the player services in step with the directory, which Amaterasu fills.
#
# Signing in already checks the directory; this covers what sign-in doesn't. Every GUARD_INTERVAL seconds:
#   - anyone no longer in the directory (disabled or deleted in Amaterasu) loses their open sessions:
#     their wiki, pad and Nextcloud sessions (and Nextcloud app passwords) are deleted, and their chat
#     account is deactivated, which logs it out everywhere;
#   - anyone back in the directory gets their chat account back (the others need nothing: they sign in again);
#   - members of event-staff hold the chat admin role, other directory users don't.
# Local accounts (hub-admin, bots) are never touched. If the directory can't be read, nothing changes.
set -uo pipefail

INTERVAL=${GUARD_INTERVAL:-20}
LDAP=${GUARD_LDAP_URL:-http://hub-ldap:17170}
CHAT=${GUARD_CHAT_URL:-http://hub-chat:3000}
LOCAL_USERS=" hub-admin rocket.cat admin hub-bind "

log() { echo "$(date -u +%FT%TZ) $*"; }

directory() { # -> {"users":[ids],"staff":[ids]} or fails
  local token
  token=$(jq -n --arg p "$HUB_LDAP_BIND_PASSWORD" '{username: "hub-bind", password: $p}' \
    | curl -fsS -m 10 -H 'Content-Type: application/json' --data @- "$LDAP/auth/simple/login" | jq -er .token) || return 1
  jq -n '{query: "{users{id} groups{displayName users{id}}}"}' \
    | curl -fsS -m 10 -H 'Content-Type: application/json' -H "Authorization: Bearer $token" --data @- "$LDAP/api/graphql" \
    | jq -ec '.data | select(.users | length > 0)
        | {users: [.users[].id], staff: [.groups[] | select(.displayName == "event-staff") | .users[].id]}'
}

# Directory ids are [a-z0-9._-] (Amaterasu makes them so); anything else is left out rather than quoted
sql_list() { jq -r '[.[] | select(test("^[a-z0-9._-]{1,64}$")) | "\u0027\(.)\u0027"] | join(",")'; }

wiki() { # BookStack: sessions and remember-me tokens of LDAP users no longer in the directory
  local ids=$1
  MYSQL_PWD=$HUB_WIKI_DB_PASSWORD mariadb -h hub-wiki-db -u bookstack bookstack -N -e "
    DELETE s FROM sessions s JOIN users u ON u.id = s.user_id
      WHERE u.external_auth_id <> '' AND u.external_auth_id NOT IN ($ids);
    SELECT ROW_COUNT();
    UPDATE users SET remember_token = NULL
      WHERE external_auth_id <> '' AND external_auth_id NOT IN ($ids) AND remember_token IS NOT NULL;" 2>&1 \
    | awk '/^[0-9]+$/ && $1 > 0 { print "wiki: ended " $1 " session(s)" } !/^[0-9]+$/ { print "wiki: " $0 }' | while read -r l; do log "$l"; done
}

pad() { # HedgeDoc: sessions whose passport user is an LDAP user no longer in the directory
  local ids=$1
  PGPASSWORD=$HUB_HEDGEDOC_DB_PASSWORD psql -h hub-db -U hedgedoc -d hedgedoc -qtA -v ON_ERROR_STOP=1 -c "
    WITH gone AS (DELETE FROM \"Sessions\" WHERE data::json -> 'passport' ->> 'user' IN (
      SELECT id::text FROM \"Users\" WHERE profileid LIKE 'LDAP-%' AND substr(profileid, 6) NOT IN ($ids))
      RETURNING 1) SELECT count(*) FROM gone;" 2>&1 \
    | awk '/^[0-9]+$/ && $1 > 0 { print "pad: ended " $1 " session(s)" } !/^[0-9]+$/ { print "pad: " $0 }' | while read -r l; do log "$l"; done
}

CHAT_AUTH=""
chat_api() { # METHOD PATH [JSON]
  local args=(-sS -m 15 -X "$1" -H "X-Auth-Token: ${CHAT_AUTH%% *}" -H "X-User-Id: ${CHAT_AUTH##* }"
    -H 'x-2fa-method: password' -H "x-2fa-code: $CHAT_2FA" -H 'Content-Type: application/json')
  [ $# -lt 3 ] || args+=(--data "$3")
  curl "${args[@]}" "$CHAT/api/v1/$2"
}
chat_login() {
  local r
  r=$(jq -n --arg p "$HUB_CHAT_ADMIN_PASSWORD" '{user: "hub-admin", password: $p}' \
    | curl -fsS -m 15 -H 'Content-Type: application/json' --data @- "$CHAT/api/v1/login") || return 1
  CHAT_AUTH="$(jq -r .data.authToken <<<"$r") $(jq -r .data.userId <<<"$r")"
}
chat() { # Rocket.Chat: active only while in the directory; admin role for event-staff
  local dir=$1 list
  [ -n "$CHAT_AUTH" ] || chat_login || { log "chat: cannot sign in as hub-admin"; return; }
  list=$(chat_api GET 'users.list?count=0')
  if [ "$(jq -r '.success // false' <<<"$list" 2>/dev/null)" != true ]; then
    CHAT_AUTH=""; chat_login || return; list=$(chat_api GET 'users.list?count=0')
  fi
  jq -r --argjson d "$dir" --arg skip "$LOCAL_USERS" '
    .users[]? | select(.type == "user" and (.username as $u | $skip | contains(" " + $u + " ") | not))
    | (.username as $u | ($d.users | index($u)) != null) as $in
    | (.username as $u | ($d.staff | index($u)) != null) as $staff
    | ((.roles // []) | index("admin") != null) as $admin
    | if ($in | not) and .active then "deactivate \(._id) \(.username)"
      elif $in and (.active | not) then "activate \(._id) \(.username)"
      else empty end,
      if $in and $staff and ($admin | not) then "grant \(._id) \(.username)"
      elif $admin and ($staff | not) then "revoke \(._id) \(.username)"
      else empty end' <<<"$list" 2>/dev/null \
  | while read -r what id name; do
      case $what in
        deactivate|activate)
          r=$(chat_api POST users.setActiveStatus "$(jq -nc --arg i "$id" --argjson a "$([ "$what" = activate ] && echo true || echo false)" '{userId: $i, activeStatus: $a}')") ;;
        grant)  r=$(chat_api POST roles.addUserToRole "$(jq -nc --arg u "$name" '{roleId: "admin", username: $u}')") ;;
        revoke) r=$(chat_api POST roles.removeUserFromRole "$(jq -nc --arg u "$name" '{roleId: "admin", username: $u}')") ;;
      esac
      if [ "$(jq -r '.success // false' <<<"$r" 2>/dev/null)" = true ]; then log "chat: $what $name"; else log "chat: $what $name failed: $(head -c 200 <<<"$r")"; fi
    done
}

files() { # Nextcloud: sessions and app passwords (oc_authtoken) of LDAP users no longer in the directory
  local ids=$1
  PGPASSWORD=$HUB_NEXTCLOUD_DB_PASSWORD psql -h hub-db -U nextcloud -d nextcloud -qtA -v ON_ERROR_STOP=1 -c "
    WITH gone AS (DELETE FROM oc_authtoken WHERE uid IN (SELECT owncloud_name FROM oc_ldap_user_mapping)
      AND uid NOT IN ($ids) RETURNING 1) SELECT count(*) FROM gone;" 2>&1 \
    | awk '/^[0-9]+$/ && $1 > 0 { print "files: ended " $1 " session(s) and app password(s)" } !/^[0-9]+$/ { print "files: " $0 }' \
    | while read -r l; do log "$l"; done
}

CHAT_2FA=$(printf '%s' "${HUB_CHAT_ADMIN_PASSWORD:-}" | sha256sum | cut -d' ' -f1)
log "hub-guard: every ${INTERVAL}s"
while :; do
  if dir=$(directory); then
    ids=$(jq '.users' <<<"$dir" | sql_list)
    [ -z "${HUB_WIKI_DB_PASSWORD:-}" ] || wiki "$ids"
    [ -z "${HUB_HEDGEDOC_DB_PASSWORD:-}" ] || pad "$ids"
    [ -z "${HUB_CHAT_ADMIN_PASSWORD:-}" ] || chat "$dir"
    [ -z "${HUB_NEXTCLOUD_DB_PASSWORD:-}" ] || files "$ids"
  else
    log "directory unreadable; nothing changed"
  fi
  sleep "$INTERVAL"
done
