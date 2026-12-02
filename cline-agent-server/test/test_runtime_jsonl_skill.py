from hashlib import sha256
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest


script = Path(__file__).resolve().parents[2] / "coding-agent-node/skills/data-acquisition/scripts/runtime_jsonl.py"
spec = importlib.util.spec_from_file_location("runtime_jsonl", script)
runtime_jsonl = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runtime_jsonl)


class RuntimeJsonlTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.workspace = Path(directory.name).resolve()
        self.files = []
        self.datasets = []

    def register(self, path, data):
        file = self.workspace / path
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_bytes(data)
        entry = {"path": path, "size": len(data), "sha256": sha256(data).hexdigest(), "objectVersion": "v1"}
        self.files.append(entry)
        return entry

    def add_dataset(self, reference, body, count, status="DELIVERED_SNAPSHOT"):
        path = f"input/data/{len(self.datasets)}/rows.jsonl"
        file = self.register(path, body)
        self.datasets.append({"datasetReference": reference, "path": path, "bytes": file["size"],
                              "sha256": file["sha256"], "rowCount": count, "format": "JSON_LINES",
                              "inputStatus": status})
        return self.workspace / path

    def seal(self, complete=True):
        supply = {"schemaVersion": "native-data-supply-inventory.v1", "datasets": self.datasets,
                  "deliveredRows": sum(x["rowCount"] for x in self.datasets),
                  "deliveredSnapshotBytes": sum(x["bytes"] for x in self.datasets),
                  "supplyFacts": {"deliveryComplete": complete}}
        self.register("input/data/inventory/data-supply-manifest.json", json.dumps(supply).encode())
        manifest = {"schemaVersion": "coding_node_input.v1", "taskId": "task", "runId": "run",
                    "inputSnapshotVersion": "snapshot", "files": self.files}
        (self.workspace / "input/manifest.json").write_text(json.dumps(manifest), encoding="utf-8")

    def test_verified_data_distinguishes_missing_null_and_zero_rows(self):
        self.add_dataset("rows", b'{"field":1}\n{"field":null}\n{}\n', 3)
        self.add_dataset("empty", b"", 0, "VERIFIED_EMPTY_SNAPSHOT")
        self.seal()
        report = runtime_jsonl.summarize(self.workspace, [], ["field"])
        self.assertEqual(report["deliveryStatus"], "SUCCESS")
        self.assertEqual(report["inputSnapshotVersion"], "snapshot")
        self.assertEqual(report["datasets"][0]["fieldCounts"]["field"], {"integer": 1, "null": 1, "missing": 1})
        self.assertTrue(report["datasets"][1]["verifiedEmpty"])

    def test_missing_or_changed_snapshot_does_not_become_empty(self):
        self.add_dataset("good", b"{}\n", 1)
        tampered = self.add_dataset("changed", b'{"v":1}\n', 1)
        missing = self.add_dataset("missing", b"{}\n", 1)
        self.seal()
        tampered.write_bytes(b'{"v":2}\n')
        missing.unlink()
        report = runtime_jsonl.summarize(self.workspace, [], [])
        self.assertEqual(report["deliveryStatus"], "PARTIAL_SUCCESS")
        self.assertEqual(report["datasets"][1]["error"], "DATASET_INTEGRITY_MISMATCH")
        self.assertEqual(report["datasets"][2]["error"], "DATASET_FILE_UNAVAILABLE")
        self.assertNotIn("rowCount", report["datasets"][2])

    def test_incomplete_upstream_is_retained_when_selected_file_is_intact(self):
        self.add_dataset("rows", b"{}\n", 1)
        self.seal(complete=False)
        report = runtime_jsonl.summarize(self.workspace, ["rows"], [])
        self.assertEqual(report["deliveryStatus"], "PARTIAL_SUCCESS")
        self.assertEqual(report["datasets"][0]["deliveryStatus"], "SUCCESS")

    def test_supply_manifest_must_match_task_manifest_before_reading_data(self):
        self.add_dataset("rows", b"{}\n", 1)
        self.seal()
        manifest = self.workspace / "input/data/inventory/data-supply-manifest.json"
        manifest.write_bytes(manifest.read_bytes() + b" ")
        with self.assertRaisesRegex(ValueError, "SUPPLY_MANIFEST_INTEGRITY_MISMATCH"):
            runtime_jsonl.summarize(self.workspace, [], [])


if __name__ == "__main__":
    unittest.main()
