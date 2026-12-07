#!/usr/bin/env bash
# Builds the agent image and the demo lab images, and saves them into mock/images/ for the Docker
# mock to load at start. Run once, and again after changing the agent or a lab.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
labs="$root/amaterasu-labs/make-images.sh"
[ -x "$labs" ] || { echo "prepare: needs amaterasu-labs/make-images.sh (the demo labs)" >&2; exit 1; }
mkdir -p "$here/images"
docker build -q --build-arg GIT_SHA="$(git -C "$root" rev-parse --short HEAD)" -t amaterasu-docker-agent:mock "$root/amaterasu-docker-agent" >/dev/null
docker save -o "$here/images/agent.tar" amaterasu-docker-agent:mock
"$labs" --save "$here/images/labs.tar"
ls -lh "$here/images"
