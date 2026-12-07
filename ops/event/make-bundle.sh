#!/usr/bin/env bash
# Builds the offline bundle on the home network: amaterasu-<sha>.tar.gz (every image the compose
# file uses, all profiles but mock, saved into images.tar, plus the compose file, .env.example,
# ops/ and VERSION), its .sha256, and a copy of amaterasu.sh to install it with.
#
#   ops/event/make-bundle.sh SHA [--build] [--dry-run] [--out DIR]
#
# SHA is a 7-character commit of main that GitLab CI built and deployed: rest and web come from
# registry.local.infernokun.com/infernokun/project-amaterasu/amaterasu-<service>:<sha> (docker login
# there first). --build builds them from this checkout instead (SHA defaults to HEAD).
set -euo pipefail

SRC=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
REGISTRY=${REGISTRY:-registry.local.infernokun.com}
NAMESPACE=${NAMESPACE:-infernokun/project-amaterasu}
TAG='' BUILD=false DRY=false OUT=$PWD

die() { echo "make-bundle: $*" >&2; exit 1; }
while [ $# -gt 0 ]; do
  case $1 in
    --build) BUILD=true ;;
    --dry-run) DRY=true ;;
    --out) OUT=${2:?--out needs a directory}; shift ;;
    -h|--help) sed -n '2,10p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    -*) die "unknown option $1" ;;
    *) [ -z "$TAG" ] || die "one sha only"; TAG=$1 ;;
  esac
  shift
done
if $BUILD; then
  head=$(git -C "$SRC" rev-parse --short=7 HEAD)
  TAG=${TAG:-$head}
  [ "$TAG" = "$head" ] || die "--build builds this checkout ($head), not $TAG; check out $TAG first"
  [ -z "$(git -C "$SRC" status --porcelain -- amaterasu-rest amaterasu-web)" ] \
    || echo "make-bundle: warning, amaterasu-rest or amaterasu-web has uncommitted changes; they go in as $TAG" >&2
fi
[ -n "$TAG" ] || die "usage: $0 SHA [--build] [--dry-run] [--out DIR]"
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
ours=("$REGISTRY/$NAMESPACE/amaterasu-rest:$TAG" "$REGISTRY/$NAMESPACE/amaterasu-web:$TAG")
built() { $BUILD && [[ " ${ours[*]} " == *" $1 "* ]]; }

name=amaterasu-$TAG
files=(docker-compose.yml .env.example ops)
echo "bundle: $OUT/$name.tar.gz (+ .sha256 and amaterasu.sh)"
for i in "${images[@]}"; do
  if built "$i"; then echo "image: $i (built here)"; else echo "image: $i"; fi
done
printf 'file:  %s\n' "${files[@]}"
$DRY && exit 0

if $BUILD; then
  # Same as the GitLab build jobs
  docker buildx build --load --target runtime-stage --build-arg PROJECT=amaterasu-rest --build-arg GIT_SHA="$TAG" \
    -t "${ours[0]}" "$SRC/amaterasu-rest"
  docker buildx build --load --target runtime-stage --build-arg GIT_SHA="$TAG" -t "${ours[1]}" "$SRC/amaterasu-web"
fi
for i in "${images[@]}"; do
  built "$i" && continue
  docker pull -q "$i" >/dev/null 2>&1 || docker image inspect "$i" >/dev/null 2>&1 \
    || die "could not pull $i (docker login $REGISTRY? did CI build $TAG? --build makes it from this checkout)"
done

mkdir -p "$OUT"
OUT=$(cd "$OUT" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir "$work/$name"
(cd "$SRC" && cp -R "${files[@]}" "$work/$name/")
# Built from a working tree: never ship a local .env or dumps
find "$work/$name/ops" \( -name '.env' -o -name '.env.*' -o -name '*.dump' \) -exec rm -rf {} +
printf 'REGISTRY=%s\nNAMESPACE=%s\nTAG=%s\n' "$REGISTRY" "$NAMESPACE" "$TAG" > "$work/$name/VERSION"
echo "saving ${#images[@]} images"
docker save -o "$work/$name/images.tar" "${images[@]}"
tar -C "$work" -czf "$OUT/$name.tar.gz.part" "$name"
mv "$OUT/$name.tar.gz.part" "$OUT/$name.tar.gz"
(cd "$OUT" && sha256sum "$name.tar.gz" > "$name.tar.gz.sha256")
cp "$SRC/ops/event/amaterasu.sh" "$OUT/amaterasu.sh"
echo "done: $OUT/$name.tar.gz ($(du -h "$OUT/$name.tar.gz" | cut -f1)), $name.tar.gz.sha256, amaterasu.sh"
