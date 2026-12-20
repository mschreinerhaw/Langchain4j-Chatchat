#!/usr/bin/env bash
# Run on the build host with a server-built JAR and a fresh release tag.
set -euo pipefail
test "$#" = 2 || { echo "Usage: $0 app.jar release-tag" >&2; exit 2; }
[[ -s $1 && $2 =~ ^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,119}$ ]] || exit 2
dir=$(cd "$(dirname "$0")" && pwd)
base=runtime-os-api-runtime:17.0.18-sql30
target=chatchat-api:$2
exec 9>/run/lock/chatchat-api-image.lock
flock -n 9
if docker image inspect "$target" >/dev/null 2>&1; then
  echo "Release tag already exists" >&2; exit 1
fi
layers=$(docker image inspect "$base" -f '{{len .RootFS.Layers}}')
(( layers <= 16 )) || { echo "Unexpected runtime layer count" >&2; exit 1; }
ctx=$(mktemp -d)
mkdir "$ctx/build"
trap 'rm -rf -- "$ctx"' EXIT
install -m 0644 "$1" "$ctx/build/app.jar"
sha=$(sha256sum "$ctx/build/app.jar" | cut -d' ' -f1)
docker build --network none --pull=false -f "$dir/Dockerfile.api-release" \
  --build-arg http_proxy --build-arg https_proxy --build-arg HTTP_PROXY --build-arg HTTPS_PROXY \
  --build-arg "JAR_SHA256=$sha" --iidfile "$ctx/id" "$ctx/build"
id=$(cat "$ctx/id")
count=$(docker image inspect "$id" -f '{{len .RootFS.Layers}}')
# BuildKit may include an empty WORKDIR layer in addition to user creation and COPY.
(( count <= layers+3 ))
docker image inspect "$base" "$id" | python3 -c '
import json, sys
base, release = [x["RootFS"]["Layers"] for x in json.load(sys.stdin)]
if release[:len(base)] != base: sys.exit("Unexpected runtime parent")
'
test "$(docker run --rm --network none --entrypoint sha256sum "$id" /srv/app/app.jar | cut -d' ' -f1)" = "$sha"
docker tag "$id" "$target"
docker image inspect "$target" -f '{{.Id}} layers={{len .RootFS.Layers}} bytes={{.Size}}'
