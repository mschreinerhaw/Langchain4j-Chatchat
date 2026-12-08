#!/usr/bin/env bash
set -euo pipefail

cline_image=${1:?Pass the pinned Cline Worker image}
opencode_image=${2:?Pass the pinned OpenCode Worker image}
test_storage=${3:?Pass an independent test storage path}
root=$(mktemp -d "${test_storage%/}/runtime-worker-quota.XXXXXXXX")
chmod 0755 "$root"
mount_dir="$root/workspace"
loop=''
mkdir "$mount_dir"

cleanup() {
    if mountpoint -q "$mount_dir"; then umount -- "$mount_dir"; fi
    if [[ -n "$loop" ]]; then losetup --detach "$loop"; fi
    rm -rf -- "$root"
}
trap cleanup EXIT

cat >"$root/overflow.py" <<'PY'
import errno
import hashlib
import os
from pathlib import Path

root = Path('/workspace')
assert os.getuid() == 10001
assert not Path('/proof/neighbor').exists()
marker = root / 'kept.txt'
marker.write_text('Native Worker storage proof\n', encoding='utf-8')
before = hashlib.sha256(marker.read_bytes()).hexdigest()
written = 0
data = b'a' * (1024 * 1024)
with (root / 'overflow.bin').open('wb', buffering=0) as stream:
    try:
        while written < 64 * len(data):
            written += stream.write(data)
            os.fsync(stream.fileno())
        raise AssertionError('Writing past the backing filesystem capacity was permitted')
    except OSError as error:
        assert error.errno == errno.ENOSPC, error
assert 0 < written < 64 * len(data)
assert hashlib.sha256(marker.read_bytes()).hexdigest() == before
print(f'ENOSPC after {written} bytes; surviving artifact SHA-256 {before}')
PY
chmod 0444 "$root/overflow.py"

for entry in "CLINE=$cline_image" "OPENCODE=$opencode_image"; do
    engine=${entry%%=*}
    image=${entry#*=}
    image_id=$(docker image inspect --format '{{.Id}}' "$image")
    backing="$root/$engine.ext4"
    fallocate -l 48M "$backing"
    mkfs.ext4 -q -F -m 0 "$backing"
    loop=$(losetup --find --show "$backing")
    mount -t ext4 -o nodev,nosuid,noexec "$loop" "$mount_dir"
    chown 10001:10001 "$mount_dir"
    printf '%s %s\n' "$engine" "$image_id"
    if [[ "$engine" == OPENCODE ]]; then
        docker run --rm --network none --read-only --cap-drop ALL --security-opt no-new-privileges \
            --user 10001:10001 --mount "type=bind,src=$mount_dir,dst=/workspace" \
            --entrypoint node "$image_id" --input-type=module -e '
                import { boundedWorkerStorage } from "/opt/runtime-os/coding-node/service/src/worker-executor-policy.mjs";
                const policy = { workersRoot: "/workspace", hostWorkersRoot: "/workspace", maxWorkers: 1,
                  workerStorage: { mountPath: "/workspace", maxBytes: 48 * 1024 * 1024 } };
                console.log(JSON.stringify(boundedWorkerStorage(policy)));
            '
    fi
    docker run --rm --network none --read-only --cap-drop ALL --security-opt no-new-privileges \
        --pids-limit 64 --memory 256m --user 10001:10001 \
        --mount "type=bind,src=$mount_dir,dst=/workspace" \
        --mount "type=bind,src=$root/overflow.py,dst=/proof/overflow.py,readonly" \
        --entrypoint /usr/local/bin/python3 "$image_id" -I -B /proof/overflow.py
    umount -- "$mount_dir"
    mount -t ext4 -o ro,nodev,nosuid,noexec "$loop" "$mount_dir"
    sha256sum "$mount_dir/kept.txt"
    umount -- "$mount_dir"
    losetup --detach "$loop"
    loop=''
    test -z "$(losetup --associated "$backing")"
    rm -- "$backing"
    printf '%s test mount, loop device, and backing file released\n' "$engine"
done
