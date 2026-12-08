#!/usr/bin/env bash
# Run at home, with internet: downloads Docker Engine and the compose plugin for one Linux release
# (amd64), plus every package they need that a minimal install of it lacks, into one folder that
# setup-host.sh installs from offline: a small local repository (apt, dnf or apk) with SHA256SUMS.
#
#   fetch-packages.sh [--os OS] [--out DIR] [--dry-run] [--list]
#
# OS is a key from --list, e.g. ubuntu-26.04 (the default; Kubuntu and other Ubuntu 26.04 flavours
# too), debian-13, fedora-45, el-10 (RHEL, Rocky, Alma) or alpine-3.24. DOCKER_VERSION pins Docker on
# apt and dnf, in that package manager's version format; default: newest. Alpine gets its own docker.
set -euo pipefail

# key image family repo (Docker's apt/dnf repository; alpine uses its own community repository)
TARGETS="
ubuntu-26.04 ubuntu:resolute-20261123   apt https://download.docker.com/linux/ubuntu|resolute
ubuntu-24.04 ubuntu:noble-20261120.1    apt https://download.docker.com/linux/ubuntu|noble
debian-13    debian:trixie-20261123-slim   apt https://download.docker.com/linux/debian|trixie
debian-12    debian:bookworm-20261123-slim apt https://download.docker.com/linux/debian|bookworm
fedora-45    fedora:45                  dnf https://download.docker.com/linux/fedora/45
fedora-44    fedora:44                  dnf https://download.docker.com/linux/fedora/44
el-10        rockylinux:10.3.20261112   dnf https://download.docker.com/linux/rhel/10
el-9         rockylinux:9.9.20261112    dnf https://download.docker.com/linux/rhel/9
alpine-3.24  alpine:3.24.4              apk -
alpine-3.23  alpine:3.23.8              apk -
"
OS=ubuntu-26.04 OUT='' DRY=false

die() { echo "fetch-packages: $*" >&2; exit 1; }
while [ $# -gt 0 ]; do
  case $1 in
    --os) OS=${2:?--os needs a key from --list}; shift ;;
    --out) OUT=${2:?--out needs a directory}; shift ;;
    --dry-run) DRY=true ;;
    --list) echo "$TARGETS" | awk 'NF {print $1 "\t" $2}'; exit 0 ;;
    -h|--help) sed -n '2,10p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) die "unknown option $1" ;;
  esac
  shift
done
read -r _ IMAGE FAMILY REPO < <(echo "$TARGETS" | awk -v k="$OS" '$1 == k') || true
[ -n "${IMAGE:-}" ] || die "unknown OS '$OS'; --list shows the choices"
OUT=${OUT:-$PWD/docker-packages-$OS}
case $FAMILY in
  # iproute2: BusyBox's ip cannot make the player VLAN
  apk) PACKAGES="docker docker-cli-compose docker-openrc iproute2" ;;
  # iptables-nft: Docker on EL 10 does not require iptables, and on Fedora it would pull the legacy one,
  # whose rules the agent (nft) would not see
  dnf) PACKAGES="docker-ce docker-ce-cli containerd.io docker-compose-plugin iptables-nft" ;;
  apt) PACKAGES="docker-ce docker-ce-cli containerd.io docker-compose-plugin" ;;
esac

echo "packages: $PACKAGES for $OS${DOCKER_VERSION:+ (docker $DOCKER_VERSION)}"
echo "resolved in: $IMAGE (linux/amd64, $FAMILY)"
echo "into: $OUT"
$DRY && exit 0
mkdir -p "$OUT"
OUT=$(cd "$OUT" && pwd)
[ -z "$(ls -A "$OUT")" ] || die "$OUT is not empty"

# Each script resolves the dependencies against the image as it comes, before any tool is added,
# so nothing a minimal install might lack is left out
apt_script='
  cp /var/lib/dpkg/status /tmp/status.clean
  apt-get update -qq
  apt-get install -y -qq --no-install-recommends ca-certificates curl dpkg-dev >/dev/null
  install -d -m 0755 /etc/apt/keyrings
  curl -fsSL "${REPO%|*}/gpg" -o /etc/apt/keyrings/docker.asc
  echo "deb [arch=amd64 signed-by=/etc/apt/keyrings/docker.asc] ${REPO%|*} ${REPO#*|} stable" > /etc/apt/sources.list.d/docker.list
  apt-get update -qq
  wanted=""
  for p in $PACKAGES; do
    case $p in docker-ce|docker-ce-cli) wanted="$wanted $p${DOCKER_VERSION:+=$DOCKER_VERSION}" ;; *) wanted="$wanted $p" ;; esac
  done
  rm -f /var/cache/apt/archives/*.deb
  apt-get install -y -qq --download-only --no-install-recommends -o Dir::State::status=/tmp/status.clean $wanted >/dev/null
  cp /var/cache/apt/archives/*.deb /out/
  cd /out
  dpkg-scanpackages --multiversion . /dev/null > Packages 2>/dev/null
  for p in $PACKAGES; do dpkg-deb --showformat="\${Package} \${Version}\n" -W ./"${p}"_*.deb; done > VERSIONS
  sha256sum ./*.deb Packages VERSIONS > SHA256SUMS'
dnf_script='
  printf "[docker-ce-stable]\nname=Docker CE Stable\nbaseurl=%s/x86_64/stable\nenabled=1\ngpgcheck=1\ngpgkey=%s/gpg\n" \
    "$REPO" "${REPO%/*}" > /etc/yum.repos.d/docker-ce.repo
  wanted=""
  for p in $PACKAGES; do
    case $p in docker-ce|docker-ce-cli) wanted="$wanted $p${DOCKER_VERSION:+-$DOCKER_VERSION}" ;; *) wanted="$wanted $p" ;; esac
  done
  # dnf5 (Fedora) downloads with "download --resolve"; dnf4 (EL) with "install --downloadonly"
  if dnf --version 2>/dev/null | grep -q dnf5; then
    dnf download -y --resolve --setopt=install_weak_deps=False --destdir /tmp/rpms $wanted >/dev/null
  else
    dnf install -y --setopt=install_weak_deps=False --downloadonly --destdir /tmp/rpms $wanted >/dev/null
  fi
  # Copied out first: dnf4 empties the download folder after its next transaction
  cp /tmp/rpms/*.rpm /out/
  dnf install -y -q createrepo_c >/dev/null
  cd /out
  createrepo_c -q .
  rpm -qp --qf "%{NAME} %{EPOCH}:%{VERSION}-%{RELEASE}\n" $(for p in $PACKAGES; do ls ./"$p"-[0-9]*.rpm; done) \
    | sed "s/ (none):/ /" > VERSIONS
  sha256sum ./*.rpm repodata/* VERSIONS > SHA256SUMS'
apk_script='
  apk update -q
  # apk looks for REPO/<arch>/APKINDEX.tar.gz
  mkdir /out/x86_64
  apk fetch -q -R -o /out/x86_64 $PACKAGES
  cd /out/x86_64
  # apk 3 finds a package at REPO/<spec>, and its default spec puts noarch ones under noarch/
  if apk --version | grep -q "apk-tools [3-9]"; then
    apk mkndx -q --pkgname-spec "x86_64/\${name}-\${version}.apk" -o APKINDEX.tar.gz ./*.apk
  else
    apk index -q -o APKINDEX.tar.gz ./*.apk
  fi
  for p in $PACKAGES; do ls ./"$p"-[0-9]*.apk | sed "s|^\./\(.*\)-\([0-9][^-]*-r[0-9]*\)\.apk$|\1 \2|"; done > ../VERSIONS
  cd /out
  sha256sum x86_64/* VERSIONS > SHA256SUMS'
case $FAMILY in apt) script=$apt_script ;; dnf) script=$dnf_script ;; apk) script=$apk_script ;; esac

docker run --rm --platform linux/amd64 -v "$OUT:/out" \
  -e DEBIAN_FRONTEND=noninteractive -e PACKAGES="$PACKAGES" -e REPO="$REPO" -e OS="$OS" -e DOCKER_VERSION="${DOCKER_VERSION:-}" \
  -e OWNER="$(id -u):$(id -g)" "$IMAGE" sh -euc 'trap "chown -R \"\$OWNER\" /out" EXIT
'"$script"'
  echo "$OS" > /out/OS
  sha256sum OS >> SHA256SUMS'
echo "done: $OUT"
cat "$OUT/VERSIONS"
