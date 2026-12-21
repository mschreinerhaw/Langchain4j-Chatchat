#!/bin/bash
set -euo pipefail
: "${BASE:?use a pinned experiment baseline}"
test "$(docker image inspect "$BASE" -f '{{.Id}}')" = "$(cat ../A.sha)"
mkdir -p ../evidence
for spec in off0000 b1000 c1100 d1111 lazy1110 excel1101; do
  flags=${spec: -4}
  tag=chatchat-worker:sdk110-${spec:0:-4}
  docker build --network none --pull=false -f scripts/analysis-221/Dockerfile --build-arg BASE="$BASE" \
    --build-arg ANALYSIS_TOOLS=${flags:0:1} --build-arg OPTIMIZED_SKILLS=${flags:1:1} \
    --build-arg LAZY_SCAN=${flags:2:1} --build-arg EXCEL_REUSE=${flags:3:1} -t "$tag" .
  docker image inspect "$tag" -f '{{.Id}}' > "../evidence/$spec.sha"
  run(){ docker run --rm --network none --cpus 2 --memory 2g --pids-limit 256 -e POLARS_MAX_THREADS=2 \
    -v "$PWD/cline-agent-server/test:/opt/runtime-os/coding-node/service/test:ro" \
    -v "$PWD/deploy/docker/python-runtime/analysis-sdk/tests:/tests:ro" --entrypoint "$1" "$tag" "${@:2}"; }
  if [ "$spec" = d1111 ] || [ "$spec" = off0000 ];then
    run python3 -m pytest -p no:cacheprovider -q /tests
    run node --test test/opencode-native-boundaries.test.mjs test/opencode-analysis.test.mjs
  fi
  enabled=()
  if [ "${flags:0:1}" = 1 ];then enabled=(--enabled);fi
  run node test/probe-analysis-tools.mjs "${enabled[@]}" | tee "../evidence/$spec.probe"
done
