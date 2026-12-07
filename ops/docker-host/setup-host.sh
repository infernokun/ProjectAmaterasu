#!/usr/bin/env bash
# Run on each lab laptop (Debian 13, offline), as root: turns it into an Amaterasu Docker lab server
# from the event bundle built with make-bundle.sh --lab-server.
#
#   sudo bash setup-host.sh BUNDLE.tar.gz --management-address 192.168.10.11 --player-address 192.168.20.11
#        [--bastion-ports 22000-22999] [--no-firewall] [--dry-run]
#
# Installs Docker from the bundle's packages, writes /etc/docker/daemon.json, keeps the laptop awake
# with the lid shut, loads the agent and lab images, starts the agent on the management address, and
# adds firewall rules (see ops/docker-host/README.md). Safe to run again, e.g. with a newer bundle.
set -euo pipefail

# The agent (amaterasu-docker-agent/API.md): host networking, HTTPS on the management address
AGENT_PORT=8443
AGENT_DATA=/var/lib/amaterasu-agent
AGENT_CONFIG=/etc/amaterasu-agent
AGENT_TOKEN_FILE=$AGENT_CONFIG/token

INSTALL_DIR=/opt/amaterasu-lab-server
DOCKER_PACKAGES=(docker-ce docker-ce-cli containerd.io docker-compose-plugin)
ADDRESS_POOL=10.200.0.0/16

BUNDLE='' MGMT='' PLAYER='' PORTS=22000-22999 FIREWALL=true DRY=false
die() { echo "setup-host: $*" >&2; exit 1; }
say() { echo "== $*"; }
run() { if $DRY; then echo "+ $*"; else "$@"; fi; }
while [ $# -gt 0 ]; do
  case $1 in
    --management-address) MGMT=${2:?}; shift ;;
    --player-address) PLAYER=${2:?}; shift ;;
    --bastion-ports) PORTS=${2:?}; shift ;;
    --no-firewall) FIREWALL=false ;;
    --dry-run) DRY=true ;;
    -h|--help) sed -n '2,11p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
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
  [ -n "$MGMT_IF" ] || die "no interface has $MGMT; configure the management network first (README)"
  [ -n "$PLAYER_IF" ] || die "no interface has $PLAYER; configure the player VLAN first (README)"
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
if ! $DRY; then
  for f in debs/Packages agent-image.tar agent-image.txt lab-images.tar; do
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
daemon=$(cat <<JSON
{
  "default-address-pools": [{"base": "$ADDRESS_POOL", "size": 24}],
  "ip": "127.0.0.1",
  "log-driver": "json-file",
  "log-opts": {"max-size": "10m", "max-file": "3"},
  "live-restore": true
}
JSON
)
changed=true
if [ -f /etc/docker/daemon.json ] && [ "$(cat /etc/docker/daemon.json)" = "$daemon" ]; then
  changed=false
elif [ -f /etc/docker/daemon.json ]; then
  run cp /etc/docker/daemon.json "/etc/docker/daemon.json.before-amaterasu.$(date +%s)"
fi
if $DRY; then echo "$daemon"; elif $changed; then mkdir -p /etc/docker; echo "$daemon" > /etc/docker/daemon.json; fi
run systemctl enable --quiet docker.service containerd.service
if $changed; then run systemctl restart docker.service; else run systemctl start docker.service; fi

say "keeping the laptop awake with the lid shut"
logind=$'[Login]\nHandleLidSwitch=ignore\nHandleLidSwitchExternalPower=ignore\nHandleLidSwitchDocked=ignore\nIdleAction=ignore'
if $DRY; then echo "$logind"; else mkdir -p /etc/systemd/logind.conf.d; echo "$logind" > /etc/systemd/logind.conf.d/amaterasu.conf; fi
# HUP rereads the settings without ending anyone's session
run systemctl kill -s HUP systemd-logind.service
run systemctl mask --quiet sleep.target suspend.target hibernate.target hybrid-sleep.target suspend-then-hibernate.target

say "loading the agent and lab images"
run docker load -q -i "$INSTALL_DIR/agent-image.tar"
run docker load -q -i "$INSTALL_DIR/lab-images.tar"

say "starting the agent on https://$MGMT:$AGENT_PORT"
# As amaterasu-docker-agent/docker-compose.example.yml, with its config (certificate, key, token) in
# $AGENT_CONFIG on the host, so the token has a path to read it from
compose=$(cat <<YML
name: amaterasu-agent
services:
  agent:
    image: $AGENT_IMAGE
    pull_policy: never
    restart: unless-stopped
    network_mode: host
    cap_add: [NET_ADMIN]
    environment:
      AGENT_LISTEN: "$MGMT"
      AGENT_PORT: "$AGENT_PORT"
      AGENT_PLAYER_ADDRESS: "$PLAYER"
      AGENT_BASTION_PORTS: "$PORTS"
      AGENT_TLS_SANS: "$(hostname)"
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
      - $AGENT_DATA:$AGENT_DATA
      - $AGENT_CONFIG:/config
YML
)
if $DRY; then
  echo "$compose"
else
  mkdir -p "$AGENT_DATA" "$AGENT_CONFIG"
  chmod 700 "$AGENT_DATA" "$AGENT_CONFIG"
  echo "$compose" > "$INSTALL_DIR/agent-compose.yml"
fi
run docker compose -f "$INSTALL_DIR/agent-compose.yml" up -d --pull never --wait

if $FIREWALL; then
  say "firewall rules (DOCKER-USER and INPUT), applied now and at every boot"
  lo=${PORTS%-*} hi=${PORTS#*-}
  rules=$(cat <<SH
#!/bin/sh
# Written by setup-host.sh. Bastion ports answer only on the player interface, the agent only on the
# management interface, containers cannot open connections out of Docker, and containers cannot
# reach services on the laptop itself (the agent, sshd).
set -e
add() { iptables -C "\$@" 2>/dev/null || iptables -I "\$@"; }
add DOCKER-USER -p tcp -m conntrack --ctstate NEW -m conntrack --ctorigdstport $lo:$hi ! -i $PLAYER_IF -j DROP
add DOCKER-USER -i docker0 ! -o docker0 -m conntrack --ctstate NEW -j DROP
add DOCKER-USER -i br+ ! -o br+ -m conntrack --ctstate NEW -j DROP
add INPUT -p tcp --dport $AGENT_PORT ! -i $MGMT_IF -m addrtype ! --src-type LOCAL -j DROP
add INPUT -i docker0 -m conntrack --ctstate NEW -j DROP
add INPUT -i br+ -m conntrack --ctstate NEW -j DROP
SH
)
  unit=$(cat <<UNIT
[Unit]
Description=Amaterasu lab server firewall rules
After=docker.service
Requires=docker.service
PartOf=docker.service

[Service]
Type=oneshot
RemainAfterExit=yes
ExecStart=/usr/local/sbin/amaterasu-firewall

[Install]
WantedBy=docker.service
UNIT
)
  if $DRY; then
    echo "$rules"
  else
    echo "$rules" > /usr/local/sbin/amaterasu-firewall
    chmod 755 /usr/local/sbin/amaterasu-firewall
    echo "$unit" > /etc/systemd/system/amaterasu-firewall.service
    systemctl daemon-reload
  fi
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

Add this laptop in Admin, Servers: address $MGMT, port $AGENT_PORT, and the token in
  $AGENT_TOKEN_FILE   (read it with: sudo cat $AGENT_TOKEN_FILE)
The agent's certificate fingerprint is in: docker logs amaterasu-agent-agent-1 | grep fingerprint
NEXT
