#!/bin/sh
set -eu
[ "$#" -eq 1 ] && [ -f "$1" ] || { echo '用法: sh diagnose.sh /绝对路径/网关导出.zip' >&2; exit 2; }
case "$1" in /*) file=$1 ;; *) file=$PWD/$1 ;; esac
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
cd "$here"
sha256sum -c SHA256SUMS
exec docker run --rm --pull=never --network none --read-only --cap-drop ALL --security-opt no-new-privileges --memory 512m --cpus 1 --pids-limit 64 --user 0:0 \
  -v "$file:/input.zip:ro" -v "$here/replay:/app/replay:ro" \
  -v "$here/protocol:/app/dist/protocol:ro" \
  -v "$here/field-replay.js:/app/dist/server/field-replay.js:ro" \
  llm-compatibility-gateway:rolling-v7.3-f4ce58b81 node /app/replay/diagnose.mjs
