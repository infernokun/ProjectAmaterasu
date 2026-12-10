#!/usr/bin/env bash
# Player services (the hub profile). Called by amaterasu.sh; see ops/event/hub/README.md.
#
#   hub.sh setup DIR           generate the HUB_* secrets, turn on hub + tls, start, configure the apps
#   hub.sh configure DIR       configure the apps again (idempotent), without touching .env
#   hub.sh kali DIR            write DIR/kali/: Firefox policies.json, the event root CA, install.sh
#   hub.sh wiki DIR            load the cheat sheets (ops/event/hub/wiki) into the wiki again
#
# Secrets live in DIR/.env only (mode 600) and are never printed.
set -euo pipefail
umask 027

die() { echo "hub: $*" >&2; exit 1; }
CMD=${1:-}
DIR=${2:-}
[ -n "$CMD" ] && [ -n "$DIR" ] || { sed -n '2,9p' "$0" | sed 's/^# \{0,1\}//'; exit 1; }
DIR=$(cd "$DIR" && pwd)
[ -f "$DIR/.env" ] || die "no $DIR/.env; install Amaterasu first"

compose() { docker compose --project-directory "$DIR" "$@"; }
get_env() { sed -n "s/^$1=//p" "$DIR/.env" | tail -n 1; }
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
# Hex only: safe in URLs, LDAP filters and compose interpolation
secret() { [ -n "$(get_env "$1")" ] || set_env "$1" "$(openssl rand -hex "${2:-24}")"; }
add_csv() { local cur; cur=$(get_env "$1"); [[ ",$cur," == *",$2,"* ]] || set_env "$1" "${cur:+$cur,}$2"; }
wait_for() { # NAME SECONDS CMD...
  local name=$1 t=$2; shift 2
  for _ in $(seq "$t"); do "$@" >/dev/null 2>&1 && return 0; sleep 1; done
  die "$name not ready after ${t}s (docker compose logs $name)"
}

domain() { local d; d=$(get_env HUB_DOMAIN); echo "${d:-$(get_env EVENT_HOSTNAME)}"; }
base_dn() { get_env HUB_LDAP_BASE_DN; }

# --- lldap -------------------------------------------------------------------------------------------
LDAP_UI=http://127.0.0.1:$(p=$(get_env HUB_LDAP_UI_PORT); echo "${p:-8783}")
ldap_token() {
  jq -n --arg p "$(get_env HUB_LDAP_ADMIN_PASSWORD)" '{username: "admin", password: $p}' \
    | curl -fsS -H 'Content-Type: application/json' --data @- "$LDAP_UI/auth/simple/login" | jq -r .token
}
gql() { # QUERY [VARS_JSON]
  local v=${2:-'{}'}
  jq -n --arg q "$1" --argjson v "$v" '{query: $q, variables: $v}' \
    | curl -fsS -H 'Content-Type: application/json' -H "Authorization: Bearer $TOKEN" --data @- "$LDAP_UI/api/graphql"
}
ldap_group() { # NAME -> id, created when missing
  local id
  id=$(gql '{groups{id displayName}}' | jq -r --arg n "$1" '.data.groups[] | select(.displayName == $n) | .id')
  [ -n "$id" ] || id=$(gql 'mutation($n:String!){createGroup(name:$n){id}}' "$(jq -n --arg n "$1" '{n: $n}')" | jq -r .data.createGroup.id)
  echo "$id"
}
setup_ldap() {
  wait_for hub-ldap 120 curl -fs "$LDAP_UI/health"
  TOKEN=$(ldap_token)
  [ -n "$TOKEN" ] && [ "$TOKEN" != null ] || die "cannot sign in to hub-ldap as admin"
  local exists
  exists=$(gql '{users{id}}' | jq -r '.data.users[] | select(.id == "hub-bind") | .id')
  if [ -z "$exists" ]; then
    gql 'mutation($u:CreateUserInput!){createUser(user:$u){id}}' \
      "$(jq -n --arg m "hub-bind@$(domain)" '{u: {id: "hub-bind", email: $m, displayName: "Hub services (read only)"}}')" >/dev/null
  fi
  # Applied every time, so a changed HUB_LDAP_BIND_PASSWORD takes effect
  compose exec -T -e LLDAP_ADMIN_PASSWORD="$(get_env HUB_LDAP_ADMIN_PASSWORD)" -e BIND_PASSWORD="$(get_env HUB_LDAP_BIND_PASSWORD)" hub-ldap \
    sh -c '/app/lldap_set_password --base-url http://localhost:17170 --admin-username admin \
      --admin-password "$LLDAP_ADMIN_PASSWORD" --username hub-bind --password "$BIND_PASSWORD" >/dev/null'
  local ro
  ro=$(ldap_group lldap_strict_readonly)
  gql 'mutation($u:String!,$g:Int!){addUserToGroup(userId:$u,groupId:$g){ok}}' \
    "$(jq -n --argjson g "$ro" '{u: "hub-bind", g: $g}')" >/dev/null || true
  # The groups Amaterasu fills in; made here so the apps can map them before anyone signs in
  ldap_group players >/dev/null
  ldap_group event-staff >/dev/null
  echo "directory: ok (base $(base_dn))"
}

# --- BookStack: guests read, accounts edit, event-staff administer ---------------------------------------
setup_wiki() {
  wait_for hub-wiki 300 curl -fs -o /dev/null http://127.0.0.1:8771/login
  compose exec -T -e MYSQL_PWD="$(get_env HUB_WIKI_DB_PASSWORD)" hub-wiki-db mariadb -u bookstack bookstack <<'SQL'
INSERT INTO settings (setting_key, value, type, created_at, updated_at) VALUES
  ('app-public', 'true', 'string', NOW(), NOW()),
  ('app-name', 'Cheat Sheets', 'string', NOW(), NOW()),
  ('registration-role', (SELECT id FROM roles WHERE display_name = 'Editor'), 'string', NOW(), NOW())
  ON DUPLICATE KEY UPDATE value = VALUES(value), updated_at = NOW();
UPDATE roles SET external_auth_id = 'event-staff' WHERE system_name = 'admin';
SQL
  compose exec -T hub-wiki sh -c 'cd /app/www && php artisan cache:clear -q' || true
  echo "wiki: ok"
}

# --- Cheat sheets: ops/event/hub/wiki/NN-book/{_book.md,NN-page.md} -> a "Cheat Sheets" shelf -------------
# Official books carry the tag hub-sheet=<folder> (pages: <folder>/<file>), so a re-run updates them in place,
# restores edits and removes what the repo no longer has. Players can read them but not change them.
WIKI_API=http://127.0.0.1:8771/api
wiki_token() {
  secret HUB_WIKI_API_ID 16
  secret HUB_WIKI_API_SECRET 24
  local hash
  hash=$(S="$(get_env HUB_WIKI_API_SECRET)" compose exec -T -e S hub-wiki php -r 'echo password_hash(getenv("S"), PASSWORD_BCRYPT);')
  [ -n "$hash" ] || die "could not hash the wiki API secret"
  compose exec -T -e MYSQL_PWD="$(get_env HUB_WIKI_DB_PASSWORD)" hub-wiki-db mariadb -u bookstack bookstack <<SQL
DELETE FROM api_tokens WHERE name = 'hub-sheets';
INSERT INTO api_tokens (name, token_id, secret, user_id, expires_at, created_at, updated_at)
  SELECT 'hub-sheets', '$(get_env HUB_WIKI_API_ID)', '$hash', ru.user_id, '2099-12-31', NOW(), NOW()
  FROM role_user ru JOIN roles r ON r.id = ru.role_id WHERE r.system_name = 'admin' ORDER BY ru.user_id LIMIT 1;
SQL
  WIKI_HDR=$(mktemp); chmod 600 "$WIKI_HDR"
  printf 'Authorization: Token %s:%s\n' "$(get_env HUB_WIKI_API_ID)" "$(get_env HUB_WIKI_API_SECRET)" > "$WIKI_HDR"
}
wapi() { # METHOD PATH [JSON on stdin]
  if [ "$1" = GET ] || [ "$1" = DELETE ]; then
    curl -fsS -X "$1" -H @"$WIKI_HDR" "$WIKI_API/$2"
  else
    curl -fsS -X "$1" -H @"$WIKI_HDR" -H 'Content-Type: application/json' --data-binary @- "$WIKI_API/$2"
  fi
}
wiki_tagged() { # book|page -> TSV of tag value and id
  local n=1 out
  while :; do
    out=$(wapi GET "search?count=100&page=$n&query=$(jq -rn --arg t "$1" '"[hub-sheet] {type:\($t)}" | @uri')")
    jq -r '.data[] | [(.tags[]? | select(.name == "hub-sheet") | .value), (.id | tostring)] | select(length == 2) | @tsv' <<<"$out"
    [ "$(jq '.data | length' <<<"$out")" -eq 100 ] || break
    n=$((n + 1))
  done
}
wiki_lock() { # TYPE ID: everyone reads, only the Admin role changes
  local admin
  admin=$(wapi GET 'roles?count=100' | jq '[.data[] | select(.system_name == "admin" or .display_name == "Admin")][0].id')
  jq -n --argjson a "$admin" '{role_permissions: [{role_id: $a, view: true, create: true, update: true, delete: true}],
      fallback_permissions: {inheriting: false, view: true, create: false, update: false, delete: false}}' \
    | wapi PUT "content-permissions/$1/$2" >/dev/null
}
load_wiki() {
  local src=$DIR/ops/event/hub/wiki
  [ -d "$src" ] || { echo "wiki: no $src, skipped"; return 0; }
  wiki_token
  trap 'rm -f "$WIKI_HDR"' RETURN
  local books pages shelf ids=() made=0 changed=0 removed=0 f folder name desc id tag body cur prio cmp
  books=$(wiki_tagged book); pages=$(wiki_tagged page)
  declare -A keep_b=() keep_p=()
  for folder in "$src"/[0-9]*/; do
    folder=$(basename "$folder")
    [ -f "$src/$folder/_book.md" ] || continue
    name=$(sed -n '1s/^# //p' "$src/$folder/_book.md")
    desc=$(sed -n '3p' "$src/$folder/_book.md")
    id=$(awk -F'\t' -v t="$folder" '$1 == t { print $2 }' <<<"$books")
    body=$(jq -n --arg n "$name" --arg d "$desc" --arg t "$folder" '{name: $n, description: $d, tags: [{name: "hub-sheet", value: $t}]}')
    if [ -z "$id" ]; then id=$(wapi POST books <<<"$body" | jq .id); made=$((made + 1)); else wapi PUT "books/$id" <<<"$body" >/dev/null; fi
    wiki_lock book "$id"
    keep_b[$id]=1; ids+=("$id")
    prio=0
    for f in "$src/$folder"/[0-9]*.md; do
      [ -f "$f" ] || continue
      prio=$((prio + 1))
      tag="$folder/$(basename "$f")"
      name=$(sed -n '1s/^# //p' "$f")
      id=$(awk -F'\t' -v t="$tag" '$1 == t { print $2 }' <<<"$pages")
      body=$(jq -n --arg n "$name" --rawfile m <(sed '1{/^# /d}' "$f" | sed '1{/^$/d}') --arg t "$tag" --argjson b "${ids[-1]}" --argjson p "$prio" \
        '{book_id: $b, name: $n, markdown: $m, priority: $p, tags: [{name: "hub-sheet", value: $t}]}')
      if [ -z "$id" ]; then
        id=$(wapi POST pages <<<"$body" | jq .id); made=$((made + 1))
      else
        # BookStack trims the trailing newline
        cmp='{n: .name, m: (.markdown | sub("\\s+$"; "")), b: .book_id, p: .priority}'
        cur=$(wapi GET "pages/$id" | jq -c "$cmp")
        if [ "$cur" != "$(jq -c "$cmp" <<<"$body")" ]; then
          wapi PUT "pages/$id" <<<"$body" >/dev/null; changed=$((changed + 1))
        fi
      fi
      keep_p[$id]=1
    done
  done
  while IFS=$'\t' read -r tag id; do
    [ -n "$id" ] && [ -z "${keep_p[$id]:-}" ] && { wapi DELETE "pages/$id" >/dev/null; removed=$((removed + 1)); }
  done <<<"$pages"
  while IFS=$'\t' read -r tag id; do
    [ -n "$id" ] && [ -z "${keep_b[$id]:-}" ] && { wapi DELETE "books/$id" >/dev/null; removed=$((removed + 1)); }
  done <<<"$books"
  shelf=$(wapi GET 'shelves?count=100' | jq -r '.data[] | select(.slug == "cheat-sheets") | .id' | head -1)
  body=$(jq -n --argjson b "$(printf '%s\n' "${ids[@]}" | jq -s .)" \
    '{name: "Cheat Sheets", description: "The official sheets for the labs. Search finds any command or term.", books: $b}')
  if [ -z "$shelf" ]; then shelf=$(wapi POST shelves <<<"$body" | jq .id); else wapi PUT "shelves/$shelf" <<<"$body" >/dev/null; fi
  wiki_lock bookshelf "$shelf"
  echo "wiki: cheat sheets loaded (${#ids[@]} books; $made new, $changed updated, $removed removed)"
}

# --- Nextcloud ----------------------------------------------------------------------------------------
occ() { compose exec -T -u www-data hub-files php occ "$@"; }
setup_files() {
  wait_for hub-files 600 sh -c "docker compose --project-directory '$DIR' exec -T -u www-data hub-files php occ status --output=json | grep -q '\"installed\":true'"
  occ app:enable user_ldap >/dev/null
  occ config:system:set appstoreenabled --value=false --type=boolean >/dev/null
  occ config:system:set skeletondirectory --value='' >/dev/null
  occ config:system:set has_internet_connection --value=false --type=boolean >/dev/null
  # Set at install only; follows HUB_DOMAIN when it changes
  occ config:system:set trusted_domains 1 --value="files.$(domain)" >/dev/null
  local c b
  c=$(occ ldap:show-config --output=json | jq -r 'keys[0] // empty')
  [ -n "$c" ] || c=$(occ ldap:create-empty-config | sed -n "s/.*configID '\{0,1\}\([a-z0-9]*\).*/\1/p")
  [ -n "$c" ] || die "Nextcloud did not make an LDAP configuration"
  b=$(base_dn)
  # exec would read the rest of the list as its stdin
  while read -r k v; do occ ldap:set-config "$c" "$k" "$v" >/dev/null </dev/null; done <<EOF
ldapHost hub-ldap
ldapPort 3890
ldapAgentName uid=hub-bind,ou=people,$b
ldapBase $b
ldapBaseUsers ou=people,$b
ldapBaseGroups ou=groups,$b
ldapUserFilter (objectClass=person)
ldapUserFilterObjectclass person
ldapLoginFilter (&(objectClass=person)(uid=%uid))
ldapLoginFilterUsername 1
ldapUserDisplayName cn
ldapEmailAttribute mail
ldapExpertUsernameAttr uid
ldapGroupFilter (objectClass=groupOfUniqueNames)
ldapGroupFilterObjectclass groupOfUniqueNames
ldapGroupDisplayName cn
ldapGroupMemberAssocAttr uniqueMember
turnOffCertCheck 1
ldapConfigurationActive 1
EOF
  # Through the environment: argv would show the password in ps
  compose exec -T -u www-data -e PW="$(get_env HUB_LDAP_BIND_PASSWORD)" hub-files \
    sh -c "php occ ldap:set-config '$c' ldapAgentPassword \"\$PW\" >/dev/null"
  occ ldap:test-config "$c" | grep -q 'valid' || die "Nextcloud cannot reach the directory"
  echo "files: ok"
}

# --- Rocket.Chat: #help and read-only #announcements ------------------------------------------------------
setup_chat() {
  local api=http://127.0.0.1:8773/api/v1 auth uid tok
  wait_for hub-chat 600 curl -fs http://127.0.0.1:8773/api/info
  auth=$(jq -n --arg p "$(get_env HUB_CHAT_ADMIN_PASSWORD)" '{user: "hub-admin", password: $p}' \
    | curl -fsS -H 'Content-Type: application/json' --data @- "$api/login")
  uid=$(jq -r .data.userId <<< "$auth") tok=$(jq -r .data.authToken <<< "$auth")
  [ -n "$uid" ] && [ "$uid" != null ] || die "cannot sign in to Rocket.Chat as hub-admin"
  # Setting changes also want the password, as its SHA-256
  local h; h=$(printf %s "$(get_env HUB_CHAT_ADMIN_PASSWORD)" | sha256sum | cut -d' ' -f1)
  rc() { curl -fsS -H "X-User-Id: $uid" -H "X-Auth-Token: $tok" -H 'x-2fa-method: password' -H "x-2fa-code: $h" \
    -H 'Content-Type: application/json' "$@"; }
  # Server type "Other": Active Directory (the default) searches sAMAccountName, which lldap lacks.
  # An empty value can't be set from the environment.
  rc --data '{"value":""}' "$api/settings/LDAP_Server_Type" >/dev/null
  local ch rid
  for ch in help announcements; do
    rc "$api/channels.info?roomName=$ch" >/dev/null 2>&1 || rc --data "{\"name\":\"$ch\",\"readOnly\":$([ $ch = announcements ] && echo true || echo false)}" "$api/channels.create" >/dev/null
    # Default rooms: everyone joins them at first sign-in
    rid=$(rc "$api/channels.info?roomName=$ch" | jq -r .channel._id)
    rc --data "{\"rid\":\"$rid\",\"default\":true}" "$api/rooms.saveRoomSettings" >/dev/null
  done
  rc -X POST "$api/logout" >/dev/null || true
  echo "chat: ok"
}

# --- Uptime Kuma: hub-admin, a monitor per service, the public page at / -----------------------------------
setup_status() {
  wait_for hub-status 180 curl -fs -o /dev/null http://127.0.0.1:8782/
  compose exec -T -e KUMA_PASSWORD="$(get_env HUB_STATUS_ADMIN_PASSWORD)" -e HUB_DOMAIN="$(domain)" hub-status \
    node /hub/setup.js
}

configure() {
  setup_ldap
  setup_wiki
  load_wiki
  setup_files
  setup_chat
  setup_status
  local d; d=$(domain)
  echo
  echo "Player services are up. Home page: https://home.$d"
  echo "Organizer logins (hub-admin): HUB_NEXTCLOUD_ADMIN_PASSWORD, HUB_CHAT_ADMIN_PASSWORD, HUB_STATUS_ADMIN_PASSWORD in $DIR/.env"
  echo "Directory admin UI: ssh -L 8783:127.0.0.1:8783 to this host, then http://localhost:8783 (admin, HUB_LDAP_ADMIN_PASSWORD)"
}

case $CMD in
  setup)
    command -v jq >/dev/null || die "needs jq"
    command -v openssl >/dev/null || die "needs openssl"
    ev=$(get_env EVENT_HOSTNAME)
    [ -n "$ev" ] || die "EVENT_HOSTNAME is not set in .env; the services are named under it"
    [ -n "$(get_env HUB_LDAP_BASE_DN)" ] || set_env HUB_LDAP_BASE_DN "dc=${ev//./,dc=}"
    for k in HUB_LDAP_JWT_SECRET HUB_LDAP_KEY_SEED; do secret "$k" 32; done
    for k in HUB_LDAP_ADMIN_PASSWORD HUB_LDAP_BIND_PASSWORD HUB_DB_PASSWORD HUB_NEXTCLOUD_DB_PASSWORD \
      HUB_HEDGEDOC_DB_PASSWORD HUB_WIKI_DB_PASSWORD HUB_NEXTCLOUD_ADMIN_PASSWORD HUB_CHAT_ADMIN_PASSWORD HUB_STATUS_ADMIN_PASSWORD; do secret "$k"; done
    secret HUB_PAD_SESSION_SECRET 32
    [ -n "$(get_env HUB_WIKI_APP_KEY)" ] || set_env HUB_WIKI_APP_KEY "base64:$(openssl rand -base64 32)"
    add_csv COMPOSE_PROFILES tls
    add_csv COMPOSE_PROFILES hub
    set_env HUB_PROXY on
    set_env HUB_LDAP_SYNC true
    # Caddy takes 80 and 443; the web container moves off 80
    [ "$(get_env WEB_PORT)" != 80 ] || set_env WEB_PORT 8764
    # Caddy's site list: "a, b, c"
    for s in "$ev" "$(get_env ADMIN_HOSTNAME)"; do
      sites=$(get_env TLS_SITES)
      [ -z "$s" ] || [[ ", $sites, " == *", $s, "* ]] || set_env TLS_SITES "${sites:+$sites, }$s"
    done
    compose up -d --pull never --remove-orphans
    configure
    ;;
  configure) configure ;;
  wiki) load_wiki ;;
  kali)
    out=$DIR/kali
    mkdir -p "$out"
    compose cp amaterasu-tls:/data/caddy/pki/authorities/local/root.crt "$out/amaterasu-root.crt" >/dev/null 2>&1 \
      || die "no root certificate yet; is the tls profile running?"
    d=$(domain)
    folder=$(get_env HUB_BOOKMARKS_FOLDER); folder=${folder:-Event}
    home="https://home.$d/"
    # The bookmarks both browsers get, in a folder on the toolbar
    jq -n --arg d "$d" --arg ev "$(get_env EVENT_HOSTNAME)" --arg f "$folder" '[{toplevel_name: $f}] + ([
        ["Event Hub", "home"], ["Amaterasu", ""], ["Chat", "chat"], ["Files", "files"], ["Pad", "pad"],
        ["Cheat sheets", "wiki"], ["CyberChef", "cyberchef"], ["IT-Tools", "tools"], ["DevDocs", "devdocs"],
        ["GTFOBins", "gtfobins"], ["LOLBAS", "lolbas"], ["Draw", "draw"], ["Paste", "paste"], ["Status", "status"]
      ] | map({name: .[0], url: ("https://" + (if .[1] == "" then $ev else .[1] + "." + $d end) + "/")}))' > "$out/.bookmarks.json"
    jq -n --arg h "$home" --slurpfile m "$out/.bookmarks.json" '{policies: {
        Homepage: {URL: $h, Locked: false, StartPage: "homepage"},
        DisplayBookmarksToolbar: "always",
        NoDefaultBookmarks: true,
        DNSOverHTTPS: {Enabled: false, Locked: true},
        DisableTelemetry: true,
        DisableFirefoxStudies: true,
        OverrideFirstRunPage: "",
        OverridePostUpdatePage: "",
        Certificates: {ImportEnterpriseRoots: true, Install: ["/usr/local/share/ca-certificates/amaterasu-root.crt"]},
        ManagedBookmarks: $m[0]
      }}' > "$out/policies.json"
    jq -n --arg h "$home" --slurpfile m "$out/.bookmarks.json" '{
        HomepageLocation: $h, HomepageIsNewTabPage: false, ShowHomeButton: true,
        RestoreOnStartup: 4, RestoreOnStartupURLs: [$h], NewTabPageLocation: $h,
        BookmarkBarEnabled: true, ManagedBookmarks: $m[0],
        DnsOverHttpsMode: "off", DefaultBrowserSettingEnabled: false, MetricsReportingEnabled: false
      }' > "$out/chromium.json"
    rm -f "$out/.bookmarks.json"
    cat > "$out/install.sh" <<'EOF'
#!/bin/sh
# Run as root on each Kali laptop, from this folder: trusts the event CA, and sets Firefox's and Chromium's home page and bookmarks.
set -eu
cd "$(dirname "$0")"
install -m 644 amaterasu-root.crt /usr/local/share/ca-certificates/amaterasu-root.crt
update-ca-certificates >/dev/null
install -d /etc/firefox/policies /usr/lib/firefox-esr/distribution
install -m 644 policies.json /etc/firefox/policies/policies.json
install -m 644 policies.json /usr/lib/firefox-esr/distribution/policies.json
# Chromium: home page and bookmarks by policy; its CA trust is each user's NSS database
install -d /etc/chromium/policies/managed
install -m 644 chromium.json /etc/chromium/policies/managed/event.json
if command -v certutil >/dev/null; then
  for h in /root /home/*; do
    [ -d "$h" ] || continue
    u=$(stat -c %U "$h")
    su -s /bin/sh "$u" -c "mkdir -p '$h/.pki/nssdb' && { [ -f '$h/.pki/nssdb/cert9.db' ] || certutil -d 'sql:$h/.pki/nssdb' -N --empty-password; } \
      && certutil -d 'sql:$h/.pki/nssdb' -A -t C,, -n 'Event CA' -i '$PWD/amaterasu-root.crt'" || echo "chromium CA: skipped $h"
  done
else
  echo "certutil (libnss3-tools) is missing: Chromium won't trust the event CA until it is installed and this runs again"
fi
echo "done: restart Firefox and Chromium"
EOF
    chmod 755 "$out/install.sh"
    chmod 644 "$out/policies.json" "$out/chromium.json" "$out/amaterasu-root.crt"
    echo "wrote $out (copy it to each Kali laptop and run: sudo sh install.sh)"
    openssl x509 -in "$out/amaterasu-root.crt" -noout -fingerprint -sha256
    ;;
  *) die "unknown command $CMD" ;;
esac
