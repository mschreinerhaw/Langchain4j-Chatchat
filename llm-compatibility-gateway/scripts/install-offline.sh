#!/bin/sh
set -eu
cd "$(dirname "$0")"
sha256sum -c llm-compatibility-gateway.tar.sha256
if [ ! -f .env ]; then
  echo 'Create .env from .env.example before installation' >&2
  exit 1
fi
docker image load --input llm-compatibility-gateway.tar
docker compose up --no-build --pull never -d --wait
if [ -n "${MODEL_GATEWAY_URL:-}" ]; then
  name=$(docker inspect --format '{{.Name}}' "$(docker compose ps -q llm-gateway)")
  set -- --gateway "${name#/}" --api "${MODEL_GATEWAY_API_CONTAINER:?}" --mcp "${MODEL_GATEWAY_MCP_CONTAINER:?}" --url "$MODEL_GATEWAY_URL"
  if [ "${MODEL_GATEWAY_ALLOW_HTTP:-}" = true ]; then set -- "$@" --allow-http; fi
  if [ "${MODEL_GATEWAY_RESTART_ON_CHANGE:-}" = true ]; then set -- "$@" --restart-on-change; fi
  sh gateway-trust/install.sh "$@"
fi
