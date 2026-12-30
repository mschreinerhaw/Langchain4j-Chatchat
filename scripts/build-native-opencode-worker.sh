#!/bin/sh
set -eu

repo=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
base=${1:?Pass the pinned Native Python Worker image ID}
tag=${2:?Pass the new local OpenCode Worker image tag}
work_parent=${3:?Pass a filesystem with space for the build context}
case "$base" in sha256:*) ;; *) echo 'Pinned Native Worker image ID required' >&2; exit 2;; esac
if ! printf '%s\n' "$base" | grep -Eq '^sha256:[0-9a-f]{64}$'; then exit 2; fi
docker image inspect "$base" >/dev/null
local_base="runtime-os-native-opencode-base:${base#sha256:}"
docker image tag "$base" "$local_base"
scratch=$(mktemp -d "${work_parent%/}/runtime-opencode-build.XXXXXXXX")
trap 'rm -rf -- "$scratch"' EXIT
archive=opencode-linux-x64.tar.gz
url="https://github.com/anomalyco/opencode/releases/download/v2.7.0/$archive"
if [ -n "${OPENCODE_RELEASE_ARCHIVE:-}" ]; then
    cp -- "$OPENCODE_RELEASE_ARCHIVE" "$scratch/$archive"
elif [ -n "${OPENCODE_RELEASE_PROXY:-}" ]; then
    curl --noproxy '' --proxy "$OPENCODE_RELEASE_PROXY" -fLsS --connect-timeout 12 --max-time 300 -o "$scratch/$archive" "$url"
else
    curl -fLsS --connect-timeout 12 --max-time 300 -o "$scratch/$archive" "$url"
fi
(cd "$scratch" && printf '%s  %s\n' da3079ad0a80fa2c4c751ac5a14e1d6f7877f2529cbc417a039fe563e7171c60 "$archive" | sha256sum -c -)
mkdir "$scratch/cline-agent-server" "$scratch/coding-agent-node"
cp -R "$repo/cline-agent-server/src" "$scratch/cline-agent-server/"
cp -R "$repo/coding-agent-node/src" "$repo/coding-agent-node/skills" "$scratch/coding-agent-node/"
cp -R "$repo/deploy/docker/production/licenses" "$scratch/licenses"
(cd "$scratch/licenses" && printf '%s  %s\n' \
    625f0f619133f89bbbb2abe37369613dfa1885eba1e50d02170deb62bb42cb6b OpenCode-LICENSE \
    f704446a5f1271608805598b557e4288cf8580477ea038c9c3d8b361f693f6b8 Cline-LICENSE | sha256sum -c -)
docker build --network none --pull=false --build-arg "NATIVE_WORKER_BASE=$local_base" \
    -f "$repo/deploy/docker/production/Dockerfile.native-opencode-worker" -t "$tag" "$scratch"

# Check the packaged bytes and workspace staging as the worker user before rollout.
docker run --rm --network none --entrypoint node "$tag" --input-type=module -e '
  import { mkdtempSync } from "node:fs";
  import { stageNativeSkills } from "/opt/runtime-os/coding-node/service/src/native-capability-files.mjs";
  const skills = await stageNativeSkills(mkdtempSync("/tmp/verify-skills-"), [], () => {}, {
    engineType: "OPENCODE", nativeTaskKind: "DATA_ANALYSIS",
  });
  console.log("Verified OpenCode analysis skills:", skills.length);
'
