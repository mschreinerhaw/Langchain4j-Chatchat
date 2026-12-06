#!/usr/bin/env python3
"""Check Docker and workspace peak space before building or loading a release."""

import argparse
import shutil
import subprocess
from pathlib import Path


def byte_count(text):
    try:
        value = int(text)
    except ValueError as error:
        raise argparse.ArgumentTypeError("expected a non-negative byte count") from error
    if value < 0:
        raise argparse.ArgumentTypeError("expected a non-negative byte count")
    return value


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--docker-root", type=Path, help="local Docker data directory; default: query Docker")
    parser.add_argument("--workspace", required=True, type=Path, help="existing build or staging directory")
    parser.add_argument("--docker-bytes", required=True, type=byte_count, help="peak new image and build cache bytes")
    parser.add_argument("--workspace-bytes", required=True, type=byte_count, help="peak archive and staging bytes")
    parser.add_argument("--reserve-bytes", required=True, type=byte_count, help="free bytes to preserve on each filesystem")
    args = parser.parse_args()

    try:
        docker_root = args.docker_root or Path(subprocess.check_output(
            ["docker", "info", "--format", "{{.DockerRootDir}}"], text=True).strip())
        allocations = {}
        for path, peak in ((docker_root, args.docker_bytes), (args.workspace, args.workspace_bytes)):
            path = path.resolve(strict=True)
            if not path.is_dir():
                raise ValueError(f"not a directory: {path}")
            device = path.stat().st_dev
            representative, required = allocations.get(device, (path, args.reserve_bytes))
            allocations[device] = (representative, required + peak)

        ready = True
        for path, required in allocations.values():
            available = shutil.disk_usage(path).free
            print(f"{path} available_bytes={available} required_bytes={required}")
            ready = ready and available >= required
        return 0 if ready else 1
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        parser.exit(2, f"capacity check failed: {error}\n")


if __name__ == "__main__":
    raise SystemExit(main())
