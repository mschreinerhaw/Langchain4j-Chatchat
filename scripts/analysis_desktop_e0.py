"""Engineering admission tests for the Desktop analysis experiment."""
import argparse
from datetime import datetime
from decimal import Decimal
from pathlib import Path
import subprocess
import sys
import tempfile

from analysis_artifact_ready import Stable, python_receipts, snapshot
from analysis_session_catalog import artifact, build_catalog, digest, load, stage_inputs, write

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO / "coding-agent-node/skills/dataset-oriented-analysis/template"))
from core.data_loader import load_with_provenance
from core.submit_result import submit, validate_confirmed, validate_result
from reporting.plot import write_charts


def expect_failure(callback):
    try:
        callback()
    except (ValueError, OSError):
        return
    raise AssertionError("Expected invalid input to be rejected")


def run(frozen, receipt):
    manifest = load(frozen / "manifest.json")
    for filename, expected in manifest["files"].items():
        assert digest(artifact(frozen / "workspace", filename)) == expected
    assert digest(frozen / "grader.py") == manifest["graderSha256"]
    assert digest(frozen / "prompt.txt") == manifest["promptSha256"]
    snapshots = [name for name in manifest["files"] if Path(name).suffix == ".jsonl"]
    assert len(snapshots) == 9
    main = REPO / "coding-agent-node/skills/dataset-oriented-analysis/template/main.py"
    invalid = subprocess.run([sys.executable, str(main), "--only", "example", "--submit"],
                             capture_output=True, text=True, check=False)
    assert invalid.returncode == 2 and "not allowed with argument" in invalid.stderr
    with tempfile.TemporaryDirectory() as folder:
        root = Path(folder)
        source = root / "input/sample.jsonl"
        source.parent.mkdir()
        source.write_text('{"id":"0001","n":"12","m":null,"flag":false,"time":"2024-03-13T14:15:16+08:00","p":12.10000000000000000000001,"txt":"\u4e2d\u6587","raw":"001","nan":"NaN"}\n', encoding="utf-8")
        entry = {"datasetReference": "example", "sha256": digest(source), "path": "input/sample.jsonl",
                 "format": "JSONL", "fieldSchema": {"id": "string", "n": "integer", "flag": "boolean",
                 "time": "datetime", "p": "decimal", "nan": "float"}}
        records, provenance = load_with_provenance(root, entry)
        row, = records
        assert row["txt"] == "\u4e2d\u6587" and row["id"] == "0001" and row["raw"] == "001"
        assert row["n"] == 12 and row["flag"] is False and row["m"] is None and row["nan"] is None
        assert row["time"] == datetime.fromisoformat("2024-03-13T14:15:16+08:00")
        assert row["p"] == Decimal("12.10000000000000000000001")
        assert provenance["physicalTypes"]["n"] == ["str"] and digest(source) == entry["sha256"]
        other = root / "trial"
        stage_inputs([entry], root, other, ["example"])
        assert digest(other / entry["path"]) == entry["sha256"]
        expect_failure(lambda: artifact(other, "../input/sample.jsonl"))
        measurement = {"matched": {"value": row["n"], "unit": "rows", "scope": "SNAPSHOT"},
                       "unknown": {"value": row["m"], "unit": "rows", "scope": "SNAPSHOT"}}
        result = root / "output/result/result.json"
        serialized = submit(measurement, entry, destination=result)
        payload = load(result)
        assert payload["metrics"]["unknown"]["value"] is None
        assert payload["metrics"]["unknown"]["status"] == "missing"
        assert load(result.with_suffix(".sha256.json"))["sha256"] == serialized["sha256"] == digest(result)
        validate_result(payload, {"example": entry["sha256"]})
        expect_failure(lambda: validate_result(payload, {"example": "0" * 64}))
        payload["confirmed_metrics"] = [{"status": "VERIFIED", "value": 12}]
        expect_failure(lambda: validate_confirmed(payload["confirmed_metrics"], []))
        expect_failure(lambda: validate_confirmed([{"value": True}], [{"value": 1}]))
        expect_failure(lambda: validate_confirmed([{"value": 1}, {"value": 1}], [{"value": 1}]))
        write(result, payload)
        catalog = build_catalog([{"task_id": "test", "objective": "test", "source_dataset_ids": ["example"]}],
                                {"test": {"workspace": root, "receipt": {"status": "SUCCEEDED",
                                "result": "output/result/result.json"}}}, root / "published")
        entry_result, = catalog["tasks"]
        assert entry_result["validation_status"] == "UNASSESSED"
        assert digest(artifact(root / "published", entry_result["result_path"])) == entry_result["result_sha256"]
        write_charts(payload, root / "output/charts")
        chart, = load(root / "output/charts/chart-data.json")
        assert chart["points"] == [{"metricId": "matched", "value": 12}]
        source_code = root / "output/source/calculate.py"
        source_code.parent.mkdir()
        source_code.write_text("print(12)\n", encoding="utf-8")
        submit(measurement, entry, destination=result)
        contract = {"result": "output/result/result.json", "required_fields": ["version", "metrics"],
                    "field_types": {"metrics": "dict"}, "attachments": [f"output/charts/{chart['path']}"],
                    "metric_sources": {"example": entry["sha256"]}}
        ready = Stable()
        first = snapshot(root, contract)
        assert not ready.observe(first, 1) and not ready.observe(first, 2)
        assert ready.observe(first, 3)
        result.write_text('{"partial":',encoding="utf-8")
        expect_failure(lambda: snapshot(root, contract))
        assert not ready.observe(None, 4) and not ready.observe(first, 5)
        png = root / contract["attachments"][0]
        png.write_bytes(png.read_bytes()[:30])
        expect_failure(lambda: snapshot(root, contract))
        a = root / "profile-a"
        b = root / "profile-b"
        write(a / "cline/data/sessions/id/id.messages.json", {"messages": [{"content": [{
            "type": "tool_result", "name": "run_commands", "tool_use_id": "call1",
            "content":[{"query":"python calculate.py","success":True}]}]}]})
        assert python_receipts(a) == ["call1"] and python_receipts(b) == []
    write(receipt, {"status": "PASSED", "snapshot_count": 9, "model_requests": 0,
                   "session_isolation": "directory-scoped histories and staged workspace checked offline"})


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("frozen", type=Path)
    parser.add_argument("receipt", type=Path)
    run(**vars(parser.parse_args()))
