"""Offline checks for the Worker, Java identity and installer release pins."""
from pathlib import Path
import importlib.util
import json
import re
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]


def source(path):
    return (ROOT / path).read_text(encoding="utf-8")


class ReleaseTest(unittest.TestCase):
    def test_version(self):
        version = re.search(r"export const OPENCODE_VERSION = '([0-9.]+)'",
                            source("coding-agent-node/src/opencode-session-api.js"))[1]
        self.assertRegex(version, r"^\d+\.\d+\.\d+$")
        pins = {
            "README.md": f"| OpenCode | {version} |",
            "scripts/build-native-opencode-worker.sh": f"/download/v{version}/$archive",
            "deploy/docker/production/Dockerfile.native-opencode-worker":
                f'runtime-os.opencode.version="{version}"',
            "deploy/standalone/offline-update/assemble.py": f'"opencodeVersion": "{version}"',
            "deploy/standalone/offline-update/smoke.py":
                f'"/opt/runtime-os/opencode/opencode", ("--version",), "{version}"',
            "chatchat-api/src/main/java/com/chatchat/api/runtime/coding/nativecline/NativeSiloTaskService.java":
                f"native-runtime:opencode{version}-python",
        }
        for path, pin in pins.items():
            with self.subTest(path=path):
                self.assertIn(pin, source(path))

    def test_archive(self):
        digest = re.search(r'OPENCODE_SHA = "([a-f0-9]{64})"',
                           source("deploy/standalone/offline-update/build_native.py"))[1]
        self.assertIn(digest, source("scripts/build-native-opencode-worker.sh"))
        self.assertIn(digest, source("deploy/docker/production/licenses/README.md"))
        self.assertEqual(source("deploy/docker/production/Dockerfile.native-opencode-worker").count(digest), 2)

    def test_gateway_restart_invalidates_old_trust(self):
        spec = importlib.util.spec_from_file_location("trust", ROOT / "scripts/wait-opencode-gateway-trust.py")
        trust = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(trust)
        config = dict(url="https://gateway.example/v1", api="api", mcp="mcp")
        report = dict(url=config["url"], clients=dict(api="trusted", mcp="trusted"), checkedAt=2000)
        def state(start):
            return json.dumps(dict(Running=True, Health=dict(Status="healthy"),
                                   StartedAt=f"1970-01-01T00:00:0{start}.000000000Z"))
        with patch.object(trust.subprocess, "check_output", side_effect=[state(1), state(3)]):
            self.assertFalse(trust.ready(config, report))
        with patch.object(trust.subprocess, "check_output", return_value=state(1)):
            self.assertTrue(trust.ready(config, report))
            report["clients"]["api"] = "waiting"
            self.assertFalse(trust.ready(config, report))


if __name__ == "__main__":
    unittest.main()
