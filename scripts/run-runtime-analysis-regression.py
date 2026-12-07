"""Run Runtime OS analysis regressions and the real-evidence release gate."""

import argparse
from pathlib import Path
import subprocess
import sys


ROOT = Path(__file__).resolve().parents[1]
NATIVE = (
    "model-receipt", "turn-continuation", "native-coding-recovery", "native-command-observer",
    "command-evidence-recovery", "coding-delivery", "governance-boundaries", "seal-delivery",
)
JAVA = (
    "NativeSiloTaskServiceTest", "ReportExportControllerTest", "ReportExportSourceTest",
    "NativeDeliveryPolicyTest", "LightCodingMonitorControlTest", "UserAssetControllerHttpTest",
)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("evidence", type=Path, help="Manifest of real isolated-environment evidence")
    parser.add_argument("--base", required=True, help="Commit currently released in production")
    args = parser.parse_args()
    commands = (
        (ROOT, ["node", "scripts/check-business-hardcoding.mjs", "--base", args.base]),
        (ROOT, ["node", "--test", *(f"cline-agent-server/test/{test}.test.mjs" for test in NATIVE)]),
        (ROOT / "coding-agent-node", ["node", "--test", "test/sdk-reuse-regression.test.js", "test/professional-reports.test.js"]),
        (ROOT, ["mvn", "-pl", "chatchat-api", "-am", "-Dtest=" + ",".join(JAVA),
                "-Dsurefire.failIfNoSpecifiedTests=false", "test"]),
        (ROOT, [sys.executable, "scripts/verify-runtime-analysis-evidence.py", str(args.evidence.resolve())]),
    )
    passed = True
    for cwd, command in commands:
        try:
            passed = (subprocess.run(command, cwd=cwd, check=False).returncode == 0) and passed
        except OSError as err:
            print(f"{command[0]}: {err}", file=sys.stderr)
            passed = False
    return not passed


if __name__ == "__main__":
    raise SystemExit(main())
