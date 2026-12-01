from hashlib import sha256
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest


helper = Path(__file__).resolve().parents[2] / "coding-agent-node/skills/report-generation/scripts/build_report.py"
spec = importlib.util.spec_from_file_location("build_report", helper)
engine = importlib.util.module_from_spec(spec)
spec.loader.exec_module(engine)


class DeterministicReportTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.workspace = Path(temporary.name)
        self.files = []
        data = self.file("input/data/rows.jsonl", b'{"f":null}\n{}\n')
        supply = {"schemaVersion": "native-data-supply-inventory.v1", "deliveredRows": 2,
                  "deliveredSnapshotBytes": data["size"], "supplyFacts": {"deliveryComplete": False},
                  "datasets": [{"datasetReference": "source", "rowCount": 2, "bytes": data["size"],
                                "sha256": data["sha256"], "format": "JSON_LINES", "path": data["path"],
                                "inputStatus": "DELIVERED_SNAPSHOT"}]}
        self.file("input/data/data-supply-manifest.json", engine.to_json(supply))
        (self.workspace / "input/manifest.json").write_bytes(engine.to_json({
            "schemaVersion": "coding_node_input.v1", "inputSnapshotVersion": "snapshot",
            "taskId": "task", "runId": "run", "files": self.files,
        }))
        self.model = {
            "report_type": "data_quality", "title": "<script>title</script>",
            "sections": [{"title": "Observation", "content": "<img src=x>", "evidence_references": ["source"]}],
            "metrics": [
                {"name": "Total", "dataset_reference": "source", "measure": "row_count"},
                {"name": "Nullable", "dataset_reference": "source", "measure": "null_count", "field": "f"},
            ],
            "limitations": ["Upstream delivery was incomplete."],
        }
        self.description = self.workspace / "description.json"

    def file(self, path, data):
        file = self.workspace / path
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_bytes(data)
        entry = {"path": path, "sha256": sha256(data).hexdigest(), "size": len(data), "objectVersion": "v1"}
        self.files.append(entry)
        return entry

    def test_metric_binding_escaping_and_identical_rebuild(self):
        self.model["metrics"].append({"name": "Total comparison", "dataset_reference": "source", "measure": "row_count"})
        self.model["bar_chart"] = ["Total", "Total comparison"]
        self.description.write_bytes(engine.to_json(self.model))
        a, b = (self.workspace / "output" / name for name in ("one", "two"))
        receipt = engine.build(self.workspace, self.description, a)
        self.assertEqual(engine.build(self.workspace, self.description, b), receipt)
        for name, digest in receipt["files"].items():
            self.assertEqual((a / name).read_bytes(), (b / name).read_bytes())
            self.assertEqual(sha256((a / name).read_bytes()).hexdigest(), digest)
        report = json.loads((a / "report.json").read_bytes())
        self.assertEqual([metric["value"] for metric in report["metrics"]], [2, 1, 2])
        self.assertEqual(report["status"], "PARTIAL_SUCCESS")
        html = (a / "report.html").read_text(encoding="utf-8")
        self.assertIn("&lt;script&gt;title&lt;/script&gt;", html)
        self.assertNotIn("<img", html)
        self.assertEqual(html.count('<meter min="0" max="2" value="2"'), 2)

    def test_rejects_literal_values_unknown_references_and_missing_limitations(self):
        self.model["metrics"][0]["value"] = 50
        with self.assertRaisesRegex(ValueError, "additionalProperties"):
            engine.bind_report(self.workspace.resolve(), engine.to_json(self.model))
        del self.model["metrics"][0]["value"]
        self.model["sections"][0]["evidence_references"] = ["unknown"]
        with self.assertRaisesRegex(ValueError, "Unavailable report evidence"):
            engine.bind_report(self.workspace.resolve(), engine.to_json(self.model))
        self.model["sections"][0]["evidence_references"] = ["source"]
        self.model["limitations"] = []
        with self.assertRaisesRegex(ValueError, "explicit report limitation"):
            engine.bind_report(self.workspace.resolve(), engine.to_json(self.model))

    def test_rejects_tampered_data_before_writing_output(self):
        self.description.write_bytes(engine.to_json(self.model))
        (self.workspace / "input/data/rows.jsonl").write_bytes(b'{"f":true}\n{}\n')
        output = self.workspace / "output/report"
        with self.assertRaisesRegex(ValueError, "DATASET_INTEGRITY_MISMATCH"):
            engine.build(self.workspace, self.description, output)
        self.assertFalse(output.exists())

    def test_absent_field_is_not_reported_as_zero_nulls(self):
        self.model["metrics"][1]["field"] = "absent"
        with self.assertRaisesRegex(ValueError, "Cannot count nulls in an absent field"):
            engine.bind_report(self.workspace.resolve(), engine.to_json(self.model))
        self.model["metrics"][1]["measure"] = "missing_count"
        report = engine.bind_report(self.workspace.resolve(), engine.to_json(self.model))
        self.assertEqual(report["metrics"][1]["value"], 2)


if __name__ == "__main__":
    unittest.main()
