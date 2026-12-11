#!/bin/sh
set -eu
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
if [ "${1:-}" != "verify" ] && ! docker compose version >/dev/null 2>&1; then
    RUNTIME_OS_COMPOSE_BIN="$here/bin/docker-compose"
    chmod u+x "$RUNTIME_OS_COMPOSE_BIN"
    export RUNTIME_OS_COMPOSE_BIN
fi
exec python3 "$here/update.py" "$@"
