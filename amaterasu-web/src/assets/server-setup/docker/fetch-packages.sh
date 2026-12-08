#!/usr/bin/env bash
# Run at home, with internet: downloads Docker Engine, containerd and the compose plugin for Debian 13
# (trixie) amd64, plus every package they need that a minimal Debian 13 lacks, into one folder that
# setup-host.sh installs from offline. The folder is a small apt repository (Packages) with SHA256SUMS.
#
#   ops/docker-host/fetch-packages.sh [--out DIR] [--dry-run]
#
# DOCKER_VERSION pins docker-ce and docker-ce-cli (e.g. 5:29.1.2-1~debian.13~trixie); default: newest.
set -euo pipefail

DEBIAN_IMAGE=debian:trixie-20261123-slim
PACKAGES=(docker-ce docker-ce-cli containerd.io docker-compose-plugin)
OUT=$PWD/docker-debs DRY=false

die() { echo "fetch-packages: $*" >&2; exit 1; }
while [ $# -gt 0 ]; do
  case $1 in
    --out) OUT=${2:?--out needs a directory}; shift ;;
    --dry-run) DRY=true ;;
    -h|--help) sed -n '2,9p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) die "unknown option $1" ;;
  esac
  shift
done

echo "packages: ${PACKAGES[*]}${DOCKER_VERSION:+ (docker $DOCKER_VERSION)}"
echo "resolved in: $DEBIAN_IMAGE (linux/amd64)"
echo "into: $OUT"
$DRY && exit 0
mkdir -p "$OUT"
OUT=$(cd "$OUT" && pwd)
[ -z "$(ls -A "$OUT")" ] || die "$OUT is not empty"

# The dependency list is worked out against the image's untouched package list, so the tools
# installed here (curl, dpkg-dev) do not hide a package the laptop might lack
docker run --rm --platform linux/amd64 -v "$OUT:/out" \
  -e DEBIAN_FRONTEND=noninteractive -e PACKAGES="${PACKAGES[*]}" -e DOCKER_VERSION="${DOCKER_VERSION:-}" -e OWNER="$(id -u):$(id -g)" \
  "$DEBIAN_IMAGE" bash -euo pipefail -c '
    cp /var/lib/dpkg/status /tmp/status.clean
    apt-get update -qq
    apt-get install -y -qq --no-install-recommends ca-certificates curl dpkg-dev >/dev/null
    install -d -m 0755 /etc/apt/keyrings
    curl -fsSL https://download.docker.com/linux/debian/gpg -o /etc/apt/keyrings/docker.asc
    echo "deb [arch=amd64 signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/debian trixie stable" \
      > /etc/apt/sources.list.d/docker.list
    apt-get update -qq
    wanted=""
    for p in $PACKAGES; do
      case $p in docker-ce|docker-ce-cli) wanted="$wanted $p${DOCKER_VERSION:+=$DOCKER_VERSION}" ;; *) wanted="$wanted $p" ;; esac
    done
    rm -f /var/cache/apt/archives/*.deb
    # shellcheck disable=SC2086
    apt-get install -y -qq --download-only --no-install-recommends -o Dir::State::status=/tmp/status.clean $wanted >/dev/null
    cp /var/cache/apt/archives/*.deb /out/
    cd /out
    dpkg-scanpackages --multiversion . /dev/null > Packages 2>/dev/null
    for p in $PACKAGES; do dpkg-deb --showformat="\${Package} \${Version}\n" -W ./"${p}"_*.deb; done > VERSIONS
    sha256sum ./*.deb Packages VERSIONS > SHA256SUMS
    chown -R "$OWNER" /out
  '
echo "done: $(find "$OUT" -name '*.deb' | wc -l) packages, $(du -sh "$OUT" | cut -f1)"
sed 's/^/  /' "$OUT/VERSIONS"
