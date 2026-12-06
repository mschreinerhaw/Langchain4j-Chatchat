import importlib.util
from contextlib import redirect_stdout
from io import StringIO
import json
import os
from pathlib import Path
from types import SimpleNamespace
import tempfile
import unittest
from unittest.mock import patch


SCRIPT = (Path(__file__).resolve().parents[1] /
          "skills/framework-discovery/scripts/framework_probe.py")
SPEC = importlib.util.spec_from_file_location("framework_probe", SCRIPT)
probe = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(probe)


class FrameworkProbeTest(unittest.TestCase):
    def test_distinguishes_cgroup_limits_and_unknown_or_measured_oom(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "cgroup.controllers").touch()
            (root / "memory.max").write_text("1073741824")
            (root / "memory.events").write_text("oom 0\noom_kill 0\n")
            (root / "cpu.max").write_text("max 100000")
            observed = probe.sandbox_resources(root)
            self.assertEqual(observed["memoryLimitBytes"], {"status": "limited", "value": 1073741824})
            self.assertEqual(observed["oomKills"], 0)
            self.assertEqual(observed["cpuQuotaMicroseconds"]["status"], "unlimited")
            self.assertEqual(observed["pidLimit"]["status"], "unknown")
            (root / "memory.events").unlink()
            self.assertIsNone(probe.sandbox_resources(root)["oomKills"])

    def test_reads_local_constraints_and_omits_repository_references(self):
        former = Path.cwd()
        with tempfile.TemporaryDirectory() as directory:
            try:
                os.chdir(directory)
                Path("pyproject.toml").write_text(
                    '[project]\nrequires-python = ">=3.11"\ndependencies = ["sample>=2", '
                    '"private-package @ https://user:secret@example.invalid/archive.zip"]\n',
                    encoding="utf-8",
                )
                Path("package.json").write_text('{"dependencies":{"express":"^5"}}', encoding="utf-8")
                result = probe.inventory([], [], include_project=True)["projectDependencies"]
            finally:
                os.chdir(former)
        self.assertEqual(result["pyproject.toml"]["dependencies"],
                         ["sample>=2", "private-package [direct reference omitted]"])
        self.assertEqual(result["package.json"]["dependencies"], {"express": "^5"})

    def test_resolves_reexports_and_inherited_signatures_without_importing(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            package = root / "example"
            package.mkdir()
            exported = package / "__init__.py"
            exported.write_text("from .implementation import *\n", encoding="utf-8")
            implementation = package / "implementation.py"
            implementation.write_text(
                "raise AssertionError('The probe must not import this file')\n"
                "class Parent:\n"
                "    def lookup(self, key: str, *, default=None):\n"
                "        \"\"\"Look up a value.\"\"\"\n"
                "class Catalog(Parent):\n"
                "    pass\n", encoding="utf-8")
            dist = SimpleNamespace(
                version="2.1",
                files=[exported.relative_to(root), implementation.relative_to(root)],
                locate_file=lambda path: root / path,
            )
            index = probe.PackageSource(dist)
            hit = index.find("example", ("Catalog", "lookup"), set())
            self.assertEqual(hit["signature"], "lookup(self, key: str, *, default=None)")
            self.assertEqual(hit["source"], "example/implementation.py")
            self.assertEqual(hit["documentation"], "Look up a value.")
            self.assertIsNone(index.find("example", ("Catalog", "missing"), set()))
            qualified = probe.api_report("example", "example.Catalog", "lookup", index)
            self.assertEqual(qualified["object"], "Catalog.lookup")
            self.assertEqual(qualified["signature"], hit["signature"])

            output = StringIO()
            with patch.object(probe, "installed", return_value=dist), redirect_stdout(output):
                with patch.object(probe.sys, "argv", ["probe", "batch", "example",
                                                       "example:missing", "example:Catalog.lookup"]):
                    self.assertEqual(probe.main(), 0)
            self.assertEqual([row["status"] for row in json.loads(output.getvalue())],
                             ["not_resolved_statically", "declared"])


if __name__ == "__main__":
    unittest.main()
