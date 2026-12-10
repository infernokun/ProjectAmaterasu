#!/usr/bin/env bash
# Builds the offline bundle on the home network: amaterasu-<sha>.tar.gz (every image the compose
# file uses, all profiles but mock, saved into images.tar, plus the compose file, .env.example,
# ops/ and VERSION), its .sha256, and a copy of amaterasu.sh to install it with.
#
#   ops/event/make-bundle.sh SHA [--build] [--lab-server] [--host-os KEY,...] [--dry-run] [--out DIR]
#
# SHA is a 7-character commit of main that GitLab CI built and deployed: rest and web come from
# registry.local.infernokun.com/infernokun/project-amaterasu/amaterasu-<service>:<sha> (docker login
# there first). --build builds them from this checkout instead (SHA defaults to HEAD).
# --lab-server also packs what Docker lab servers need into lab-server/: the Docker packages for each
# --host-os (fetch-packages.sh --list shows the keys; default ubuntu-26.04, which Kubuntu uses too), the
# agent image built from amaterasu-docker-agent, the lab images from amaterasu-labs/make-images.sh and
# the setup files, which setup-host.sh installs. The setup files live in
# amaterasu-web/src/assets/server-setup/docker, where the web app serves them in its server guide.
set -euo pipefail

SRC=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
REGISTRY=${REGISTRY:-registry.local.infernokun.com}
NAMESPACE=${NAMESPACE:-infernokun/project-amaterasu}
TAG='' BUILD=false LAB_SERVER=false HOST_OS=ubuntu-26.04 DRY=false OUT=$PWD

die() { echo "make-bundle: $*" >&2; exit 1; }
while [ $# -gt 0 ]; do
  case $1 in
    --build) BUILD=true ;;
    --lab-server) LAB_SERVER=true ;;
    --host-os) HOST_OS=${2:?--host-os needs keys, e.g. ubuntu-26.04,el-10}; shift ;;
    --dry-run) DRY=true ;;
    --out) OUT=${2:?--out needs a directory}; shift ;;
    -h|--help) sed -n '2,14p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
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
[ -n "$TAG" ] || die "usage: $0 SHA [--build] [--lab-server] [--host-os KEY,...] [--dry-run] [--out DIR]"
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
setup=$SRC/amaterasu-web/src/assets/server-setup/docker
files=(docker-compose.yml .env.example ops)
agent_image=amaterasu-docker-agent:$TAG
IFS=, read -r -a host_os <<< "$HOST_OS"
if $LAB_SERVER; then
  known=$("$setup/fetch-packages.sh" --list | cut -f1)
  for os in "${host_os[@]}"; do
    grep -qx -- "$os" <<< "$known" || die "unknown --host-os $os; one of: $(tr '\n' ' ' <<< "$known")"
  done
  [ -f "$SRC/amaterasu-docker-agent/Dockerfile" ] || die "--lab-server needs amaterasu-docker-agent/ in this checkout"
  [ -x "$SRC/amaterasu-labs/make-images.sh" ] || die "--lab-server needs amaterasu-labs/ in this checkout"
fi
echo "bundle: $OUT/$name.tar.gz (+ .sha256 and amaterasu.sh$($LAB_SERVER && echo ", setup-host.sh"))"
for i in "${images[@]}"; do
  if built "$i"; then echo "image: $i (built here)"; else echo "image: $i"; fi
done
printf 'file:  %s\n' "${files[@]}"
if $LAB_SERVER; then
  echo "lab server: $agent_image (built here from amaterasu-docker-agent)"
  "$SRC/amaterasu-labs/make-images.sh" --list | sed 's/^/lab server: /'
  echo "lab server: setup files from ${setup#"$SRC"/}"
  for os in "${host_os[@]}"; do
    "$setup/fetch-packages.sh" --dry-run --os "$os" --out "lab-server/packages/$os" | sed 's/^/lab server: /'
  done
fi
$DRY && exit 0

if $BUILD; then
  # Same as the GitLab build jobs
  docker buildx build --load --target runtime-stage --build-arg PROJECT=amaterasu-rest --build-arg GIT_SHA="$TAG" \
    -t "${ours[0]}" "$SRC/amaterasu-rest"
  docker buildx build --load --target runtime-stage --build-arg GIT_SHA="$TAG" -t "${ours[1]}" "$SRC/amaterasu-web"
fi
# Player-service images built from ops/event/hub at pinned upstream commits (amaterasu-hub-NAME -> hub-NAME)
for i in "${images[@]}"; do
  [[ $i == amaterasu-hub-* ]] || continue
  svc=${i#amaterasu-hub-}
  docker image inspect "$i" >/dev/null 2>&1 || cfg --profile hub build -q "hub-${svc%%:*}"
done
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
if $LAB_SERVER; then
  lab=$work/$name/lab-server
  mkdir -p "$lab"
  docker buildx build --load --build-arg GIT_SHA="$TAG" -t "$agent_image" "$SRC/amaterasu-docker-agent"
  docker save -o "$lab/agent-image.tar" "$agent_image"
  echo "$agent_image" > "$lab/agent-image.txt"
  "$SRC/amaterasu-labs/make-images.sh" --save "$lab/lab-images.tar"
  for os in "${host_os[@]}"; do
    "$setup/fetch-packages.sh" --os "$os" --out "$lab/packages/$os"
  done
  cp -R "$setup" "$lab/setup"
fi
tar -C "$work" -czf "$OUT/$name.tar.gz.part" "$name"
mv "$OUT/$name.tar.gz.part" "$OUT/$name.tar.gz"
(cd "$OUT" && sha256sum "$name.tar.gz" > "$name.tar.gz.sha256")
cp "$SRC/ops/event/amaterasu.sh" "$OUT/amaterasu.sh"
$LAB_SERVER && cp "$setup/setup-host.sh" "$OUT/setup-host.sh"
echo "done: $OUT/$name.tar.gz ($(du -h "$OUT/$name.tar.gz" | cut -f1)), $name.tar.gz.sha256, amaterasu.sh$($LAB_SERVER && echo ", setup-host.sh")"
