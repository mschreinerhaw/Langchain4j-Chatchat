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

    def descriptor(self):
        return {
            "schemaVersion": "runtime-report-descriptor.v1",
            "report_type": "standard_analysis", "title": "Frozen report",
            "theme": "financial-research", "layout": "cards",
            "sections": [{"title": "Snapshot", "components": [
                {"type": "metric_card", "label": "Delivered rows", "data_ref": "source", "measure": "row_count"},
                {"type": "text", "content": "<script>literal text</script>", "evidence_references": ["source"]},
                {"type": "table", "title": "Coverage", "rows": [
                    {"label": "Absent field", "data_ref": "source", "measure": "null_count", "field": "absent"}]},
            ]}],
            "limitations": ["Only the supplied snapshot is covered."],
        }

    def test_descriptor_binds_and_renders_ordered_components_and_shared_pdf_input(self):
        self.description.write_bytes(engine.to_json(self.descriptor()))
        inputs = []

        def printer(html):
            inputs.append(html)
            return b"%PDF-1.7\n%%EOF\n"

        output = self.workspace / "output" / "report"
        receipt = engine.build(self.workspace, self.description, output, pdf_renderer=printer)
        self.assertEqual(receipt["entry"], "report.html")
        entry = output / receipt["entry"]
        html = entry.read_text(encoding="utf-8")
        self.assertEqual(inputs, [entry.read_bytes()])
        self.assertEqual(receipt["files"][receipt["entry"]], sha256(entry.read_bytes()).hexdigest())
        self.assertEqual(receipt["files"]["report.pdf"], sha256((output / "report.pdf").read_bytes()).hexdigest())
        self.assertIn('data-theme="financial-research"', html)
        self.assertIn('class="kpis"', html)
        self.assertLess(html.index("Delivered rows"), html.index("literal text"))
        self.assertLess(html.index("literal text"), html.index("Coverage"))
        self.assertIn("&lt;script&gt;", html)
        self.assertNotIn("input/data/", html)
        bound = json.loads((output / "report.json").read_bytes())
        self.assertEqual(bound["sections"][0]["components"][0]["value"], 2)
        self.assertEqual(bound["sections"][0]["components"][2]["rows"][0]["status"], "MISSING")

    def test_descriptor_distinguishes_empty_unknown_and_unlisted_references(self):
        supply_file = self.workspace / "input/data/data-supply-manifest.json"
        supply = json.loads(supply_file.read_bytes())
        for ref, status in [("empty", "VERIFIED_EMPTY_SNAPSHOT"), ("unknown", "SOURCE_STATUS_UNKNOWN")]:
            snap = self.file(f"input/data/{ref}.jsonl", b"")
            supply["datasets"].append({"datasetReference": ref, "rowCount": 0, "bytes": 0,
                                       "sha256": snap["sha256"], "path": snap["path"], "format": "JSON_LINES",
                                       "inputStatus": status})
        updated = engine.to_json(supply)
        supply_file.write_bytes(updated)
        self.files[1].update(size=len(updated), sha256=sha256(updated).hexdigest())
        manifest_file = self.workspace / "input/manifest.json"
        manifest = json.loads(manifest_file.read_bytes())
        manifest_file.write_bytes(engine.to_json({**manifest, "files": self.files}))
        descriptor = self.descriptor()
        rows = descriptor["sections"][0]["components"][2]["rows"]
        rows[:] = [{"label": k, "data_ref": k, "measure": "row_count"} for k in ("empty", "unknown")]
        bound = engine.bind_report(self.workspace.resolve(), engine.to_json(descriptor))
        self.assertEqual([(r["value"], r["status"]) for r in bound["sections"][0]["components"][2]["rows"]],
                         [(0, "VERIFIED_EMPTY"), (None, "UNKNOWN")])
        rows[0]["data_ref"] = "other"
        with self.assertRaisesRegex(ValueError, "DATASET_NOT_IN_SUPPLY_INVENTORY"):
            engine.bind_report(self.workspace.resolve(), engine.to_json(descriptor))

    def test_descriptor_rejects_literal_values_and_invalid_pdf_keeps_output_unpublished(self):
        descriptor = self.descriptor()
        metric = descriptor["sections"][0]["components"][0]
        metric["value"] = 91
        with self.assertRaisesRegex(ValueError, "Invalid report description"):
            engine.bind_report(self.workspace.resolve(), engine.to_json(descriptor))
        del metric["value"]
        self.description.write_bytes(engine.to_json(descriptor))
        output = self.workspace / "output" / "bad"
        with self.assertRaisesRegex(ValueError, "invalid or oversized PDF"):
            engine.build(self.workspace, self.description, output, pdf_renderer=lambda _: b"<html/>")
        self.assertFalse(output.exists())

    def test_registered_components_declare_valid_schemas_and_unique_versions(self):
        registry = engine.skill_module("report-generation", "component_registry.py").builtins()
        schema = json.loads((engine.ROOT / "schemas" / "report-descriptor.json").read_bytes())
        for component in registry.components.values():
            self.assertIn(component.config_schema.rsplit("/", 1)[-1], schema["$defs"])
            self.assertRegex(component.component_version, r"^\d+\.\d+\.\d+$")
            self.assertTrue(component.print_renderer)
        with self.assertRaisesRegex(ValueError, "Duplicate report component"):
            registry.register(registry["chart"])
        with self.assertRaisesRegex(ValueError, "Unknown report component"):
            registry["unknown"]

    def test_chart_points_are_bound_and_missing_points_remain_unknown(self):
        descriptor = self.descriptor()
        components = descriptor["sections"][0]["components"]
        chart = {"type": "chart", "title": "Observed count", "kind": "line",
                 "categories": ["First", "Second"], "series": [{"label": "Counts", "points": [
                     {"label": "Known", "data_ref": "source", "measure": "row_count"},
                     {"label": "Unknown", "data_ref": "source", "measure": "null_count", "field": "absent"},
                 ]}]}
        components.append(chart)
        self.description.write_bytes(engine.to_json(descriptor))
        output = self.workspace / "output" / "fallback"
        engine.build(self.workspace, self.description, output)
        bound = json.loads((output / "report.json").read_bytes())["sections"][0]["components"][-1]
        self.assertEqual([p["value"] for p in bound["series"][0]["points"]], [2, None])
        self.assertFalse(bound["ready"])
        rendered = (output / "report.html").read_text(encoding="utf-8")
        self.assertIn("Observed count", rendered)
        self.assertIn("\u7c7b\u522b", rendered)
        self.assertIn("\u5df2\u6838\u9a8c\u6570\u636e\u4e0d\u8db3", rendered)
        self.assertFalse((output / "assets").exists())
        chart["series"][0]["points"][1]["value"] = 4
        with self.assertRaisesRegex(ValueError, "Invalid report description"):
            engine.bind_report(self.workspace, engine.to_json(descriptor))
        chart["series"][0]["points"].pop()
        with self.assertRaisesRegex(ValueError, "CHART_POINT_COUNT_MISMATCH"):
            engine.bind_report(self.workspace, engine.to_json(descriptor))

    def lock_projection(self, *, approved):
        rows = [
            {"blocking_transaction": "blocker-1", "waiting_transaction": "waiter-1",
             "wait_ms": 125, "state": "WAITING"},
            {"blocking_transaction": "blocker-2", "waiting_transaction": "waiter-2",
             "wait_ms": 500, "state": "LOCK_WAIT"},
        ]
        lines = b"".join(json.dumps(row, separators=(",", ":")).encode() + b"\n" for row in rows)
        snapshot = self.file("input/data/locks.jsonl", lines)
        supply_path = self.workspace / "input/data/data-supply-manifest.json"
        supply = json.loads(supply_path.read_bytes())
        entry = {"datasetReference": "locks", "rowCount": len(rows), "bytes": len(lines),
                 "sha256": snapshot["sha256"], "path": snapshot["path"], "format": "JSON_LINES",
                 "inputStatus": "DELIVERED_SNAPSHOT"}
        if approved:
            entry["reportProjection"] = "mysql-lock-waits.v1"
        supply["datasets"].append(entry)
        supply["deliveredRows"] += len(rows)
        supply["deliveredSnapshotBytes"] += len(lines)
        updated = engine.to_json(supply)
        supply_path.write_bytes(updated)
        self.files[1].update(size=len(updated), sha256=sha256(updated).hexdigest())
        manifests = self.workspace / "input/manifest.json"
        manifest = json.loads(manifests.read_bytes())
        manifests.write_bytes(engine.to_json({**manifest, "files": self.files}))
        return {"type": "lock_wait_graph", "title": "Lock waits", "data_ref": "locks"}

    def test_lock_graph_requires_explicit_frozen_projection(self):
        descriptor = self.descriptor()
        descriptor["sections"][0]["components"].append(self.lock_projection(approved=False))
        item = engine.bind_report(self.workspace, engine.to_json(descriptor))["sections"][0]["components"][-1]
        self.assertFalse(item["ready"])
        self.assertEqual(item["state"], "NOT_AUTHORIZED")
        self.assertNotIn("edges", item)

    def test_lock_graph_only_contains_verified_projected_relationships(self):
        descriptor = self.descriptor()
        graph = self.lock_projection(approved=True)
        descriptor["sections"][0]["components"].append(graph)
        item = engine.bind_report(self.workspace, engine.to_json(descriptor))["sections"][0]["components"][-1]
        self.assertTrue(item["ready"])
        self.assertEqual(sorted(edge["wait_ms"] for edge in item["edges"]), [125, 500])
        self.assertTrue(all(edge["blocking"].startswith("T-") for edge in item["edges"]))
        self.assertNotIn("blocker-1", json.dumps(item))
        graph["edges"] = []
        with self.assertRaisesRegex(ValueError, "Invalid report description"):
            engine.bind_report(self.workspace, engine.to_json(descriptor))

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
