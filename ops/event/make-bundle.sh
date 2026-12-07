#!/usr/bin/env bash
# Builds amaterasu-<TAG>.tar.gz for an offline install: every image the compose file uses (all
# profiles but mock) saved into images.tar, plus the compose file, .env.example, ops/ and VERSION.
#
#   ops/event/make-bundle.sh TAG [--no-pull] [--dry-run] [--out DIR]
#
# --no-pull uses images already on this machine. REGISTRY/NAMESPACE default to ghcr.io/infernokun.
set -euo pipefail

SRC=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
REGISTRY=${REGISTRY:-ghcr.io}
NAMESPACE=${NAMESPACE:-infernokun}
TAG='' PULL=true DRY=false OUT=$PWD

die() { echo "make-bundle: $*" >&2; exit 1; }
while [ $# -gt 0 ]; do
  case $1 in
    --no-pull) PULL=false ;;
    --dry-run) DRY=true ;;
    --out) OUT=${2:?--out needs a directory}; shift ;;
    -*) die "unknown option $1" ;;
    *) [ -z "$TAG" ] || die "one tag only"; TAG=$1 ;;
  esac
  shift
done
[ -n "$TAG" ] || die "usage: $0 TAG [--no-pull] [--dry-run] [--out DIR]"
[[ $TAG =~ ^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$ ]] || die "bad tag '$TAG'"

# An empty env file, so a developer's .env (profiles, tags) cannot change the list
cfg() {
  REGISTRY=$REGISTRY NAMESPACE=$NAMESPACE TAG=$TAG ENCRYPTION_KEY=bundle COMPOSE_PROFILES='' \
    docker compose --project-directory "$SRC" --env-file /dev/null "$@"
}
profiles=()
while read -r p; do
  [ "$p" = mock ] || profiles+=(--profile "$p")
done < <(cfg config --profiles)
mapfile -t images < <(cfg "${profiles[@]}" config --images | sort -u)
[ ${#images[@]} -gt 0 ] || die "no images found in $SRC/docker-compose.yml"

name=amaterasu-$TAG
files=(docker-compose.yml .env.example ops)
echo "bundle: $OUT/$name.tar.gz"
printf 'image: %s\n' "${images[@]}"
printf 'file:  %s\n' "${files[@]}"
$DRY && exit 0

for i in "${images[@]}"; do
  if $PULL; then docker pull -q "$i" >/dev/null || die "could not pull $i"
  else docker image inspect "$i" >/dev/null 2>&1 || die "$i is not on this machine (drop --no-pull)"
  fi
done

mkdir -p "$OUT"
OUT=$(cd "$OUT" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir "$work/$name"
(cd "$SRC" && cp -R "${files[@]}" "$work/$name/")
# Built from a working tree, never ship a local .env or scratch files under ops/
find "$work/$name/ops" \( -name '.env' -o -name '.env.*' -o -name '*.dump' \) -exec rm -rf {} +
echo "$TAG" > "$work/$name/VERSION"
echo "saving ${#images[@]} images"
docker save -o "$work/$name/images.tar" "${images[@]}"
tar -C "$work" -czf "$OUT/$name.tar.gz.part" "$name"
mv "$OUT/$name.tar.gz.part" "$OUT/$name.tar.gz"
echo "done: $OUT/$name.tar.gz ($(du -h "$OUT/$name.tar.gz" | cut -f1))"
echo "on the laptop: tar xzf $name.tar.gz && $name/ops/event/amaterasu.sh install"
