import copy
from datetime import datetime, timezone
from pathlib import Path
import runpy
import unittest

MODULE = runpy.run_path(str(Path(__file__).with_name("cleanup-runtime-test-containers.py")))
PLAN = MODULE["plan"]
CUTOFF = datetime(2026, 12, 13, tzinfo=timezone.utc)


def fixture():
    labels = {"environment": "test", "project": "runtime", "task": "P0", "batch": "run-1",
              "commit": "a" * 40, "purpose": "fixture"}
    return {
        "Id": "1" * 64, "Name": "/fixture", "Created": "2026-12-11T00:00:00Z",
        "State": {"Status": "exited", "FinishedAt": "2026-12-12T00:00:00.000000000Z"},
        "Config": {"Labels": {"runtime-os.test." + key: value for key, value in labels.items()}},
        "HostConfig": {}, "Mounts": [],
    }


class CleanupTest(unittest.TestCase):
    def test_exact_owned_stopped_fixture(self):
        value = fixture()
        self.assertEqual([value["Id"]], [item["id"] for item in PLAN([value], "runtime", "P0", CUTOFF)])
        self.assertEqual([], PLAN([value], "runtime", "P1", CUTOFF))

    def test_preserves_running_recent_stateful_and_unlabelled(self):
        changes = [
            ("State", {"Status": "running"}),
            ("State", {"Status": "exited", "FinishedAt": "2026-12-14T00:00:00Z"}),
            ("HostConfig", {"PortBindings": {"8080/tcp": [{}]}}),
            ("Mounts", [{"Type": "volume"}]),
            ("Config", {"Labels": None}),
        ]
        for field, value in changes:
            with self.subTest(field=field, value=value):
                candidate = fixture()
                candidate[field] = value
                self.assertEqual([], PLAN([candidate], "runtime", "P0", CUTOFF))

    def test_preserves_namespace_dependency_even_with_short_id(self):
        value = fixture()
        for field, reference in (("PidMode", "container:" + value["Id"][:12]),
                                 ("Links", ["/fixture:/alias"])):
            with self.subTest(field=field):
                sidecar = copy.deepcopy(value)
                sidecar.update(Id="2" * 64, Name="/sidecar")
                sidecar["State"]["Status"] = "running"
                sidecar["HostConfig"][field] = reference
                self.assertEqual([], PLAN([value, sidecar], "runtime", "P0", CUTOFF))


if __name__ == "__main__":
    unittest.main()
