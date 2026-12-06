"""Prepare a candidate manifest from explicit workspace-relative deliverables."""

import argparse
import json
from pathlib import Path
import subprocess


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("paths", nargs="+", help="Selected output files or directories")
    args = parser.parse_args()
    installed = Path("/opt/runtime-os/coding-node/service/src/candidate-delivery.mjs")
    candidates = [installed, *(parent / "cline-agent-server/src/candidate-delivery.mjs"
                                for parent in Path(__file__).resolve().parents)]
    helper = next((path for path in candidates if path.is_file()), None)
    receipt = {"status": "FAILED", "codes": ["DELIVERY_VALIDATOR_UNAVAILABLE"], "artifactCount": 0}
    if helper is not None:
        try:
            completed = subprocess.run(["node", str(helper), *args.paths], check=False,
                                       capture_output=True, text=True, timeout=30, encoding="utf-8")
            receipt = json.loads(completed.stdout)
        except (OSError, ValueError, subprocess.TimeoutExpired):
            pass
    print(json.dumps(receipt))
    return 0 if receipt["status"] == "PASSED" else 1


if __name__ == "__main__":
    raise SystemExit(main())
