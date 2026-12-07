#!/usr/bin/env bash
# Builds every Docker lab image with its fixed tag and, with --save, writes them all to one archive
# for the offline bundle (load it on a lab server with: docker load -i <archive>).
#
#   ./make-images.sh                      build
#   ./make-images.sh --save labs.tar.gz   build, then save (.tar or .tar.gz) with a .sha256 beside it
#   ./make-images.sh --list               print the image names
#   ./make-images.sh --remove             delete the images again
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
docker_dir="$here/docker"

# Build order matters: images built FROM amaterasu-labs/bastion come after it
images=(
  "amaterasu-labs/bastion:1.0        bastion"
  "amaterasu-labs/linux-box-hunt:1.0 linux-box-hunt"
  "amaterasu-labs/web-shop:1.0       web-basics/shop"
  "amaterasu-labs/pivot-jump:1.0     pivot/jump"
  "amaterasu-labs/pivot-vault:1.0    pivot/vault"
)

names() { for entry in "${images[@]}"; do read -r name _ <<<"$entry"; echo "$name"; done; }

save=""
case "${1:-}" in
  --list) names; exit 0 ;;
  --remove) names | xargs docker image rm 2>/dev/null || true; exit 0 ;;
  --save) save="${2:?--save needs a file name}" ;;
  "") ;;
  *) echo "usage: $0 [--save FILE | --list | --remove]" >&2; exit 2 ;;
esac

for entry in "${images[@]}"; do
  read -r name dir <<<"$entry"
  echo "== $name ($dir)"
  docker build --quiet -t "$name" "$docker_dir/$dir" >/dev/null
done

# Every image a lab's compose file names must be one of ours, so nothing is pulled at the event
built=$(names)
for compose in "$docker_dir"/*/compose.yml; do
  for image in $(docker compose -f "$compose" config --images); do
    if ! grep -qxF "$image" <<<"$built"; then
      echo "$compose uses $image, which this script does not build" >&2
      exit 1
    fi
  done
done

if [ -n "$save" ]; then
  echo "== saving to $save"
  mapfile -t all < <(names)
  case "$save" in
    *.gz) docker save "${all[@]}" | gzip -1 > "$save" ;;
    *) docker save -o "$save" "${all[@]}" ;;
  esac
  (cd "$(dirname "$save")" && sha256sum "$(basename "$save")" > "$(basename "$save").sha256")
  ls -lh "$save"
fi
