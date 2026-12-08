#!/bin/sh
# Run on each lab server (offline), as root: turns it into an Amaterasu Docker lab server from the
# event bundle built with make-bundle.sh --lab-server. Works on Ubuntu (and Kubuntu or other flavours),
# Debian, Fedora, RHEL/Rocky/Alma and Alpine; the bundle needs the packages for this release.
#
#   sudo sh setup-host.sh BUNDLE.tar.gz --management-address 192.168.10.11 --player-address 192.168.20.11
#        [--bastion-ports 22000-22999] [--vxlan-peers 192.168.10.11,192.168.10.12] [--os KEY] [--no-firewall] [--dry-run]
#
# Installs Docker from the bundle's packages, writes /etc/docker/daemon.json, keeps the laptop awake
# with the lid shut, loads the agent and lab images, starts the agent on the management address, and
# adds firewall rules. The files it installs are the ones the web app's server guide shows
# (lab-server/setup/ in the bundle). --os picks the bundle's package set (e.g. ubuntu-26.04) when this
# system is not recognised. --vxlan-peers lists the Proxmox hosts whose labs may share networks with
# this server's (mixed labs, over VXLAN UDP 4789). Safe to run again, e.g. with a newer bundle.
set -eu

AGENT_PORT=8443
AGENT_DIR=/opt/amaterasu-agent
AGENT_CONFIG=/etc/amaterasu-agent
AGENT_DATA=/var/lib/amaterasu-agent
AGENT_TOKEN_FILE=$AGENT_CONFIG/token
INSTALL_DIR=/opt/amaterasu-lab-server

BUNDLE='' MGMT='' PLAYER='' PORTS=22000-22999 PEERS='' OS='' FIREWALL=true DRY=false
die() { echo "setup-host: $*" >&2; exit 1; }
warn() { echo "setup-host: warning, $*" >&2; }
say() { echo "== $*"; }
run() { if $DRY; then echo "+ $*"; else "$@"; fi; }
# install FILE in the bundle's setup/ folder to TARGET, or show it on a dry run
put() { if $DRY; then echo "+ install $SETUP/$1 -> $2"; else install -D -m "${3:-644}" "$SETUP/$1" "$2"; fi; }
# write TEXT to FILE, or show it on a dry run
write() { if $DRY; then echo "+ write $2:"; echo "$1"; else printf '%s\n' "$1" > "$2"; fi; }
# check DIR's SUMS file; on a mismatch, show only the bad lines
sums_ok() { out=$(cd "$1" && sha256sum -c "$2" 2>&1) || { echo "$out" | grep -v ': OK$' >&2; return 1; }; }
while [ $# -gt 0 ]; do
  case $1 in
    --management-address) MGMT=${2:?}; shift ;;
    --player-address) PLAYER=${2:?}; shift ;;
    --bastion-ports) PORTS=${2:?}; shift ;;
    --vxlan-peers) PEERS=${2:?}; shift ;;
    --os) OS=${2:?}; shift ;;
    --no-firewall) FIREWALL=false ;;
    --dry-run) DRY=true ;;
    -h|--help) sed -n '2,15p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    -*) die "unknown option $1" ;;
    *) [ -z "$BUNDLE" ] || die "one bundle only"; BUNDLE=$1 ;;
  esac
  shift
done
[ -n "$BUNDLE" ] && [ -n "$MGMT" ] && [ -n "$PLAYER" ] \
  || die "usage: $0 BUNDLE.tar.gz --management-address IP --player-address IP [--bastion-ports LO-HI] [--os KEY] [--no-firewall] [--dry-run]"
[ -f "$BUNDLE" ] || die "no bundle at $BUNDLE"
is_ip() { echo "$1" | grep -Eq '^([0-9]{1,3}\.){3}[0-9]{1,3}$'; }
is_ip "$MGMT" || die "bad management address $MGMT"
is_ip "$PLAYER" || die "bad player address $PLAYER"
for peer in $(echo "$PEERS" | tr , " "); do is_ip "$peer" || die "bad VXLAN peer $peer"; done
echo "$PORTS" | grep -Eq '^[0-9]+-[0-9]+$' && [ "${PORTS%-*}" -lt "${PORTS#*-}" ] || die "bad port range $PORTS"
$DRY || [ "$(id -u)" = 0 ] || die "run as root (sudo)"
[ "$(uname -m)" = x86_64 ] || die "the packages are for amd64"
for tool in tar gzip ip sha256sum; do
  command -v $tool >/dev/null 2>&1 || die "$tool is missing; install it from the install media"
done

# Which package set: Ubuntu flavours and derivatives by their Ubuntu release, RHEL rebuilds by major version
# shellcheck source=/dev/null
. /etc/os-release
like=" ${ID:-} ${ID_LIKE:-} "
codename=${UBUNTU_CODENAME:-${VERSION_CODENAME:-}}
case $like in
  *" ubuntu "*) FAMILY=apt
    case $codename in resolute) key=ubuntu-26.04 ;; noble) key=ubuntu-24.04 ;; *) key=ubuntu-${VERSION_ID:-} ;; esac ;;
  *" debian "*) FAMILY=apt
    case $codename in trixie) key=debian-13 ;; bookworm) key=debian-12 ;; *) key=debian-${VERSION_ID:-} ;; esac ;;
  *" fedora "*) FAMILY=dnf
    if [ "$ID" = fedora ]; then key=fedora-${VERSION_ID:-}; else key=el-$(echo "${VERSION_ID:-}" | cut -d. -f1); fi ;;
  *" rhel "*|*" centos "*) FAMILY=dnf key=el-$(echo "${VERSION_ID:-}" | cut -d. -f1) ;;
  *" alpine "*) FAMILY=apk key=alpine-$(echo "${VERSION_ID:-}" | cut -d. -f1,2) ;;
  *) FAMILY='' key='' ;;
esac
if [ -n "$OS" ]; then
  key=$OS
  case $OS in ubuntu-*|debian-*) FAMILY=apt ;; fedora-*|el-*) FAMILY=dnf ;; alpine-*) FAMILY=apk ;; *) die "unknown --os $OS" ;; esac
fi
[ -n "$FAMILY" ] || die "${PRETTY_NAME:-this system} is not Ubuntu, Debian, Fedora, RHEL-like or Alpine; pass --os with the closest package set"
if [ -d /run/systemd/system ]; then INIT=systemd
elif command -v rc-service >/dev/null 2>&1; then INIT=openrc
else die "neither systemd nor OpenRC is running"
fi
PKG_DIR=$INSTALL_DIR/packages/$key
echo "system:     ${PRETTY_NAME:-unknown}, packages $key ($FAMILY, $INIT)"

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
  sums_ok "$(dirname "$BUNDLE")" "$(basename "$BUNDLE.sha256")" || die "checksum mismatch: $BUNDLE"
fi
# The bundle's top folder; GNU and BusyBox tar both take it as a member name
top=$(tar -tzf "$BUNDLE" | head -n 1 | cut -d/ -f1)
run mkdir -p "$INSTALL_DIR"
run tar -xzf "$BUNDLE" -C "$INSTALL_DIR" --strip-components=2 "$top/lab-server"
SETUP=$INSTALL_DIR/setup
if ! $DRY; then
  [ -d "$PKG_DIR" ] || die "the bundle has no packages for $key (it has: $(ls "$INSTALL_DIR/packages" 2>/dev/null | tr '\n' ' ')); build it with make-bundle.sh --lab-server --host-os $key"
  for f in agent-image.tar agent-image.txt lab-images.tar setup/compose.yml; do
    [ -e "$INSTALL_DIR/$f" ] || die "the bundle has no lab-server/$f; build it with make-bundle.sh --lab-server"
  done
  sums_ok "$PKG_DIR" SHA256SUMS || die "a package in the bundle is damaged"
  AGENT_IMAGE=$(cat "$INSTALL_DIR/agent-image.txt")
fi
AGENT_IMAGE=${AGENT_IMAGE:-amaterasu-docker-agent:<from the bundle>}

say "installing Docker from the bundle"
# Only the bundle's folder is a source, so nothing reaches for the network; packages already there are kept
case $FAMILY in
  apt)
    DOCKER_PACKAGES="docker-ce docker-ce-cli containerd.io docker-compose-plugin"
    list=$(mktemp)
    trap 'rm -f "$list"' EXIT
    echo "deb [trusted=yes] copy:$PKG_DIR ./" > "$list"
    run apt-get -o "Dir::Etc::SourceList=$list" -o Dir::Etc::SourceParts=- -o APT::Get::List-Cleanup=0 update -qq
    # shellcheck disable=SC2086
    run env DEBIAN_FRONTEND=noninteractive apt-get -o "Dir::Etc::SourceList=$list" -o Dir::Etc::SourceParts=- \
      -o APT::Get::List-Cleanup=0 install -y -qq --no-install-recommends $DOCKER_PACKAGES ;;
  dnf)
    DOCKER_PACKAGES="docker-ce docker-ce-cli containerd.io docker-compose-plugin iptables-nft"
    # shellcheck disable=SC2086
    run dnf install -y -q --disablerepo='*' --repofrompath="amaterasu,$PKG_DIR" --setopt=amaterasu.gpgcheck=0 \
      --setopt=install_weak_deps=False $DOCKER_PACKAGES ;;
  apk)
    DOCKER_PACKAGES="docker docker-cli-compose docker-openrc iproute2"
    # shellcheck disable=SC2086
    run apk add -q --no-network --allow-untrusted --repositories-file /dev/null --repository "$PKG_DIR" $DOCKER_PACKAGES ;;
esac

# The agent writes its rules with nftables' iptables; Docker's must land in the same tables
if ! $DRY && ! iptables -V 2>/dev/null | grep -q nf_tables; then
  for alt in update-alternatives alternatives; do
    if command -v $alt >/dev/null 2>&1 && [ -x /usr/sbin/iptables-nft ]; then
      echo "switching iptables to iptables-nft"
      $alt --set iptables /usr/sbin/iptables-nft >/dev/null
      break
    fi
  done
  iptables -V 2>/dev/null | grep -q nf_tables || die "iptables is not the nftables one ($(iptables -V 2>&1)); install iptables-nft"
fi

say "writing /etc/docker/daemon.json"
changed=true
if [ -f /etc/docker/daemon.json ] && ! $DRY \
    && [ "$(sha256sum < "$SETUP/daemon.json")" = "$(sha256sum < /etc/docker/daemon.json)" ]; then
  changed=false
elif [ -f /etc/docker/daemon.json ]; then
  run cp /etc/docker/daemon.json "/etc/docker/daemon.json.before-amaterasu.$(date +%s)"
fi
$changed && put daemon.json /etc/docker/daemon.json
if [ $INIT = systemd ]; then
  run systemctl enable --quiet docker.service containerd.service
  if $changed; then run systemctl restart docker.service; else run systemctl start docker.service; fi
else
  run rc-update -q add docker default
  if $changed; then run rc-service -q docker restart; else run rc-service -q docker start; fi
fi
# The agent needs the daemon itself, not only the service
$DRY || for _ in $(seq 30); do docker info >/dev/null 2>&1 && break; sleep 1; done

say "keeping the laptop awake with the lid shut"
if [ $INIT = systemd ]; then
  put amaterasu-logind.conf /etc/systemd/logind.conf.d/amaterasu.conf
  # HUP rereads the settings without ending anyone's session. Masking the sleep targets also stops
  # desktops (KDE, GNOME) that handle the lid themselves from suspending.
  if systemctl -q is-active systemd-logind.service; then run systemctl kill -s HUP systemd-logind.service; fi
  run systemctl mask --quiet sleep.target suspend.target hibernate.target hybrid-sleep.target suspend-then-hibernate.target
elif [ -d /etc/elogind ]; then
  put amaterasu-logind.conf /etc/elogind/logind.conf.d/amaterasu.conf
  echo "elogind reads it on the next boot"
else
  # Without elogind nothing suspends on the lid, unless acpid was told to
  if grep -rqils 'lid' /etc/acpi 2>/dev/null; then
    warn "acpid has lid rules in $(grep -rils 'lid' /etc/acpi | tr '\n' ' '); make sure none of them suspends"
  else
    echo "nothing here suspends on the lid"
  fi
fi

say "loading the agent and lab images"
run docker load -q -i "$INSTALL_DIR/agent-image.tar"
run docker load -q -i "$INSTALL_DIR/lab-images.tar"

say "starting the agent on https://$MGMT:$AGENT_PORT"
put compose.yml "$AGENT_DIR/compose.yml"
if ! $DRY; then
  mkdir -p "$AGENT_DATA" "$AGENT_CONFIG"
  chmod 700 "$AGENT_DATA" "$AGENT_CONFIG"
fi
write "AGENT_TAG=${AGENT_IMAGE#*:}
AGENT_LISTEN=$MGMT
AGENT_PLAYER_ADDRESS=$PLAYER
AGENT_BASTION_PORTS=$PORTS
AGENT_PORT=$AGENT_PORT
AGENT_VXLAN_PEERS=$PEERS
AGENT_TLS_SANS=$(cat /proc/sys/kernel/hostname)" "$AGENT_DIR/.env"
run docker compose -f "$AGENT_DIR/compose.yml" up -d --pull never --wait

if $FIREWALL; then
  say "firewall rules (DOCKER-USER and INPUT), applied now and whenever Docker starts"
  run mkdir -p /etc/default
  write "MGMT_IF=$MGMT_IF
PLAYER_IF=$PLAYER_IF
AGENT_PORT=$AGENT_PORT
BASTION_PORTS=$PORTS" /etc/default/amaterasu-firewall
  put amaterasu-firewall.sh /usr/local/sbin/amaterasu-firewall 755
  if [ $INIT = systemd ]; then
    put amaterasu-firewall.service /etc/systemd/system/amaterasu-firewall.service
    run systemctl daemon-reload
    run systemctl enable --quiet amaterasu-firewall.service
    run systemctl restart amaterasu-firewall.service
  else
    put amaterasu-firewall.openrc /etc/init.d/amaterasu-firewall 755
    run rc-update -q add amaterasu-firewall default
    run rc-service -q amaterasu-firewall restart
  fi
  # A host firewall that is on would still drop the agent's port. Docker's published bastion ports
  # pass both: ufw never sees them, and Docker adds its own firewalld zone.
  if command -v firewall-cmd >/dev/null 2>&1 && firewall-cmd --state >/dev/null 2>&1; then
    zone=$(firewall-cmd --get-zone-of-interface="$MGMT_IF" 2>/dev/null || firewall-cmd --get-default-zone)
    echo "firewalld: opening $AGENT_PORT/tcp in zone $zone"
    run firewall-cmd -q --permanent --zone="$zone" --add-port="$AGENT_PORT/tcp"
    for peer in $(echo "$PEERS" | tr , " "); do
      echo "firewalld: VXLAN (udp/4789) from $peer"
      run firewall-cmd -q --permanent --zone="$zone" \
        --add-rich-rule="rule family=ipv4 source address=$peer port port=4789 protocol=udp accept"
    done
    run firewall-cmd -q --reload
  elif command -v ufw >/dev/null 2>&1 && ufw status 2>/dev/null | grep -q 'Status: active'; then
    echo "ufw: allowing $AGENT_PORT/tcp in on $MGMT_IF"
    run ufw allow in on "$MGMT_IF" to any port "$AGENT_PORT" proto tcp
    for peer in $(echo "$PEERS" | tr , " "); do
      echo "ufw: allowing VXLAN (udp/4789) from $peer"
      run ufw allow in on "$MGMT_IF" from "$peer" to "$MGMT" port 4789 proto udp
    done
  fi
fi

say "done"
if ! $DRY; then
  echo "Docker $(docker version --format '{{.Server.Version}}'), agent $AGENT_IMAGE on $MGMT:$AGENT_PORT"
  for _ in $(seq 30); do [ -s "$AGENT_TOKEN_FILE" ] && break; sleep 1; done
  [ -s "$AGENT_TOKEN_FILE" ] || warn "the agent has not written $AGENT_TOKEN_FILE yet; see docker logs amaterasu-agent-agent-1"
fi
cat <<NEXT

Add this server in Admin, Servers: address $MGMT, port $AGENT_PORT, and the token in
  $AGENT_TOKEN_FILE   (read it with: sudo cat $AGENT_TOKEN_FILE)
The agent's certificate fingerprint is in: docker logs amaterasu-agent-agent-1 | grep fingerprint
NEXT
