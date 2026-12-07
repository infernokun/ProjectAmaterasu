#!/usr/bin/env bash
# Run on each lab server (Debian 13, offline), as root: turns it into an Amaterasu Docker lab server
# from the event bundle built with make-bundle.sh --lab-server.
#
#   sudo bash setup-host.sh BUNDLE.tar.gz --management-address 192.168.10.11 --player-address 192.168.20.11
#        [--bastion-ports 22000-22999] [--no-firewall] [--dry-run]
#
# Installs Docker from the bundle's packages, writes /etc/docker/daemon.json, keeps the laptop awake
# with the lid shut, loads the agent and lab images, starts the agent on the management address, and
# adds firewall rules. The files it installs are the ones the web app's server guide shows
# (lab-server/setup/ in the bundle). Safe to run again, e.g. with a newer bundle.
set -euo pipefail

AGENT_PORT=8443
AGENT_DIR=/opt/amaterasu-agent
AGENT_CONFIG=/etc/amaterasu-agent
AGENT_DATA=/var/lib/amaterasu-agent
AGENT_TOKEN_FILE=$AGENT_CONFIG/token
INSTALL_DIR=/opt/amaterasu-lab-server
DOCKER_PACKAGES=(docker-ce docker-ce-cli containerd.io docker-compose-plugin)

BUNDLE='' MGMT='' PLAYER='' PORTS=22000-22999 FIREWALL=true DRY=false
die() { echo "setup-host: $*" >&2; exit 1; }
say() { echo "== $*"; }
run() { if $DRY; then echo "+ $*"; else "$@"; fi; }
# install FILE in the bundle's setup/ folder to TARGET, or show it on a dry run
put() { if $DRY; then echo "+ install $SETUP/$1 -> $2"; else install -D -m "${3:-644}" "$SETUP/$1" "$2"; fi; }
while [ $# -gt 0 ]; do
  case $1 in
    --management-address) MGMT=${2:?}; shift ;;
    --player-address) PLAYER=${2:?}; shift ;;
    --bastion-ports) PORTS=${2:?}; shift ;;
    --no-firewall) FIREWALL=false ;;
    --dry-run) DRY=true ;;
    -h|--help) sed -n '2,12p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    -*) die "unknown option $1" ;;
    *) [ -z "$BUNDLE" ] || die "one bundle only"; BUNDLE=$1 ;;
  esac
  shift
done
[ -n "$BUNDLE" ] && [ -n "$MGMT" ] && [ -n "$PLAYER" ] \
  || die "usage: $0 BUNDLE.tar.gz --management-address IP --player-address IP [--bastion-ports LO-HI] [--no-firewall] [--dry-run]"
[ -f "$BUNDLE" ] || die "no bundle at $BUNDLE"
ip_re='^([0-9]{1,3}\.){3}[0-9]{1,3}$'
[[ $MGMT =~ $ip_re ]] || die "bad management address $MGMT"
[[ $PLAYER =~ $ip_re ]] || die "bad player address $PLAYER"
[[ $PORTS =~ ^([0-9]+)-([0-9]+)$ ]] && [ "${BASH_REMATCH[1]}" -lt "${BASH_REMATCH[2]}" ] || die "bad port range $PORTS"
$DRY || [ "$(id -u)" = 0 ] || die "run as root (sudo)"
# shellcheck source=/dev/null
. /etc/os-release
[ "${VERSION_ID:-}" = 13 ] || echo "setup-host: warning, this is ${PRETTY_NAME:-not Debian 13}; the packages are for Debian 13" >&2
[ "$(dpkg --print-architecture)" = amd64 ] || die "the packages are for amd64"

iface_of() { ip -o -4 addr show | awk -v a="$1" '{split($4, p, "/"); if (p[1] == a) print $2}' | head -n1; }
MGMT_IF=$(iface_of "$MGMT") PLAYER_IF=$(iface_of "$PLAYER")
if ! $DRY; then
  [ -n "$MGMT_IF" ] || die "no interface has $MGMT; configure the management network first"
  [ -n "$PLAYER_IF" ] || die "no interface has $PLAYER; configure the player VLAN first"
fi
MGMT_IF=${MGMT_IF:-<management interface>} PLAYER_IF=${PLAYER_IF:-<player interface>}
echo "management: $MGMT on $MGMT_IF, agent port $AGENT_PORT"
echo "players:    $PLAYER on $PLAYER_IF, bastion ports $PORTS"

say "unpacking the lab server files"
if [ -f "$BUNDLE.sha256" ]; then
  (cd "$(dirname "$BUNDLE")" && sha256sum -c --quiet "$(basename "$BUNDLE.sha256")") || die "checksum mismatch: $BUNDLE"
fi
run mkdir -p "$INSTALL_DIR"
run tar -xzf "$BUNDLE" -C "$INSTALL_DIR" --strip-components=2 --wildcards '*/lab-server/*'
SETUP=$INSTALL_DIR/setup
if ! $DRY; then
  for f in debs/Packages agent-image.tar agent-image.txt lab-images.tar setup/compose.yml; do
    [ -e "$INSTALL_DIR/$f" ] || die "the bundle has no lab-server/$f; build it with make-bundle.sh --lab-server"
  done
  (cd "$INSTALL_DIR/debs" && sha256sum -c --quiet SHA256SUMS) || die "a package in the bundle is damaged"
  AGENT_IMAGE=$(cat "$INSTALL_DIR/agent-image.txt")
fi
AGENT_IMAGE=${AGENT_IMAGE:-amaterasu-docker-agent:<from the bundle>}

say "installing Docker from the bundle"
# Only the bundle's folder is a source, so apt never tries the network; other lists are kept
list=$(mktemp)
trap 'rm -f "$list"' EXIT
echo "deb [trusted=yes] file:$INSTALL_DIR/debs ./" > "$list"
apt_local=(-o "Dir::Etc::SourceList=$list" -o Dir::Etc::SourceParts=- -o APT::Get::List-Cleanup=0)
run apt-get "${apt_local[@]}" update -qq
run env DEBIAN_FRONTEND=noninteractive apt-get "${apt_local[@]}" install -y -qq --no-install-recommends "${DOCKER_PACKAGES[@]}"

say "writing /etc/docker/daemon.json"
changed=true
if [ -f /etc/docker/daemon.json ] && ! $DRY && cmp -s "$SETUP/daemon.json" /etc/docker/daemon.json; then
  changed=false
elif [ -f /etc/docker/daemon.json ]; then
  run cp /etc/docker/daemon.json "/etc/docker/daemon.json.before-amaterasu.$(date +%s)"
fi
$changed && put daemon.json /etc/docker/daemon.json
run systemctl enable --quiet docker.service containerd.service
if $changed; then run systemctl restart docker.service; else run systemctl start docker.service; fi

say "keeping the laptop awake with the lid shut"
put amaterasu-logind.conf /etc/systemd/logind.conf.d/amaterasu.conf
# HUP rereads the settings without ending anyone's session
run systemctl kill -s HUP systemd-logind.service
run systemctl mask --quiet sleep.target suspend.target hibernate.target hybrid-sleep.target suspend-then-hibernate.target

say "loading the agent and lab images"
run docker load -q -i "$INSTALL_DIR/agent-image.tar"
run docker load -q -i "$INSTALL_DIR/lab-images.tar"

say "starting the agent on https://$MGMT:$AGENT_PORT"
env_file=$(cat <<ENV
AGENT_TAG=${AGENT_IMAGE#*:}
AGENT_LISTEN=$MGMT
AGENT_PLAYER_ADDRESS=$PLAYER
AGENT_BASTION_PORTS=$PORTS
AGENT_PORT=$AGENT_PORT
AGENT_TLS_SANS=$(hostname)
ENV
)
put compose.yml "$AGENT_DIR/compose.yml"
if $DRY; then
  echo "+ write $AGENT_DIR/.env:"; echo "$env_file"
else
  echo "$env_file" > "$AGENT_DIR/.env"
  mkdir -p "$AGENT_DATA" "$AGENT_CONFIG"
  chmod 700 "$AGENT_DATA" "$AGENT_CONFIG"
fi
run docker compose -f "$AGENT_DIR/compose.yml" up -d --pull never --wait

if $FIREWALL; then
  say "firewall rules (DOCKER-USER and INPUT), applied now and whenever Docker starts"
  defaults=$(printf 'MGMT_IF=%s\nPLAYER_IF=%s\nAGENT_PORT=%s\nBASTION_PORTS=%s\n' "$MGMT_IF" "$PLAYER_IF" "$AGENT_PORT" "$PORTS")
  if $DRY; then echo "+ write /etc/default/amaterasu-firewall:"; echo "$defaults"; else echo "$defaults" > /etc/default/amaterasu-firewall; fi
  put amaterasu-firewall.sh /usr/local/sbin/amaterasu-firewall 755
  put amaterasu-firewall.service /etc/systemd/system/amaterasu-firewall.service
  run systemctl daemon-reload
  run systemctl enable --quiet amaterasu-firewall.service
  run systemctl restart amaterasu-firewall.service
fi

say "done"
if ! $DRY; then
  echo "Docker $(docker version --format '{{.Server.Version}}'), agent $AGENT_IMAGE on $MGMT:$AGENT_PORT"
  for _ in $(seq 30); do [ -s "$AGENT_TOKEN_FILE" ] && break; sleep 1; done
  [ -s "$AGENT_TOKEN_FILE" ] || echo "setup-host: warning, the agent has not written $AGENT_TOKEN_FILE yet; see docker logs amaterasu-agent-agent-1" >&2
fi
cat <<NEXT

Add this server in Admin, Servers: address $MGMT, port $AGENT_PORT, and the token in
  $AGENT_TOKEN_FILE   (read it with: sudo cat $AGENT_TOKEN_FILE)
The agent's certificate fingerprint is in: docker logs amaterasu-agent-agent-1 | grep fingerprint
NEXT
