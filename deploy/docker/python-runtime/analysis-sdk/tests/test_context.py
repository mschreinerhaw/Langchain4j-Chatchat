from decimal import Decimal
from hashlib import sha256
from io import BytesIO
import json

import polars as pl
import pyarrow as pa
import pytest

from analysis_sdk import AnalysisContext, AnalysisError


def native_catalog(root, snapshots):
    files = []
    entries = []

    def deliver(path, data):
        target = root / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
        file = {"path": path, "size": len(data), "sha256": sha256(data).hexdigest(),
                "objectVersion": "fixture-version"}
        files.append(file)
        return file

    for name, extension, encoding, data, count, status in snapshots:
        file = deliver(f"input/data/{len(entries)}/{name}.{extension}", data)
        entries.append({"datasetReference": name, "path": file["path"], "format": encoding,
                        "rowCount": count, "bytes": file["size"], "sha256": file["sha256"],
                        "inputStatus": status})
    deliver("input/data/99/data-supply-manifest.json", json.dumps(
        {"schemaVersion": "native-data-supply-inventory.v1", "datasets": entries}
    ).encode())
    (root / "input/manifest.json").write_text(json.dumps({
        "schemaVersion": "coding_node_input.v1", "inputSnapshotVersion": "snapshot-1", "files": files
    }), encoding="utf-8")
    return AnalysisContext.from_task(root)


def test_native_sql_evidence_and_artifacts(tmp_path):
    ctx = native_catalog(tmp_path, [
        ("accounts", "jsonl", "JSON_LINES",
         b'{"id":"0001","debt":2.00001}\n{"id":"0002","debt":2.00002,"branch":"B"}\n',
         2, "DELIVERED_SNAPSHOT"),
        ("branches", "csv", "CSV", b"branch,name\nB,Branch B\n", 1, "DELIVERED_SNAPSHOT"),
    ])
    accounts = ctx.load_dataset("accounts", required_fields=("id", "branch"))
    assert accounts["id"].to_list() == ["0001", "0002"]
    assert accounts["branch"].to_list() == [None, "B"]
    assert ctx.profile(accounts)["fields"][2]["nulls"] == 1
    summary = ctx.query(
        "SELECT b.name, sum(a.debt) AS debt FROM accounts a LEFT JOIN branches b USING (branch) "
        "WHERE a.debt > ? GROUP BY b.name ORDER BY b.name NULLS FIRST",
        tables={"accounts": accounts, "branches": ctx.load_dataset("branches")},
        parameters=[Decimal("2.00000")],
    )
    assert summary.to_pylist() == [{"name": None, "debt": Decimal("2.00001")},
                                   {"name": "Branch B", "debt": Decimal("2.00002")}]
    assert ctx.evidence("accounts")["inputSnapshotVersion"] == "snapshot-1"
    result = ctx.write_result(summary)
    assert result == tmp_path / "output/result/result.json"
    assert json.loads(result.read_bytes())[1]["debt"] == "2.00002"
    markdown = ctx.write_report("<analysis>", summary.to_pylist())
    assert markdown == tmp_path / "output/report/report.md"
    assert b"| Branch B | 2.00002 |" in markdown.read_bytes()
    html = "output/report/visual.html"
    report = ctx.write_report("<analysis>", summary.to_pylist(), path=html)
    first = report.read_bytes()
    assert b"&lt;analysis&gt;" in first
    assert ctx.write_report("<analysis>", summary.to_pylist(), path=html).read_bytes() == first


def test_partial_and_format_handling(tmp_path):
    data = pl.DataFrame({"value": [12]})
    parquet, arrow = BytesIO(), BytesIO()
    data.write_parquet(parquet)
    data.write_ipc(arrow)
    ctx = native_catalog(tmp_path, [
        ("partial", "json", "JSON", b'[{"value":12}]', 1, "SOURCE_INCOMPLETE"),
        ("parquet", "parquet", "PARQUET", parquet.getvalue(), 1, "DELIVERED_SNAPSHOT"),
        ("arrow", "arrow", "ARROW", arrow.getvalue(), 1, "DELIVERED_SNAPSHOT"),
        ("empty", "jsonl", "JSONL", b"", 0, "VERIFIED_EMPTY_SNAPSHOT"),
    ])
    with pytest.raises(AnalysisError, match="DATASET_INCOMPLETE"):
        ctx.load_dataset("partial")
    with pytest.raises(AnalysisError, match="DATASET_NOT_FOUND"):
        ctx.load_dataset("absent")
    for name in ("partial", "parquet", "arrow"):
        assert ctx.load_dataset(name, allow_partial=True).to_dicts() == data.to_dicts()
    assert ctx.load_dataset("empty", schema_overrides={"value": pl.Int64}).is_empty()
    with pytest.raises(AnalysisError, match="FIELD_NOT_FOUND"):
        ctx.load_dataset("parquet", required_fields=("other",))


def test_integrity_and_query_configuration(tmp_path):
    ctx = native_catalog(tmp_path, [
        ("sample", "jsonl", "JSONL", b'{"value":12}\n', 1, "DELIVERED_SNAPSHOT"),
    ])
    with pytest.raises(AnalysisError, match="SQL_EXECUTION_ERROR"):
        ctx.query("SELECT 1; SELECT 2", tables={})
    row = ctx.query(
        "SELECT current_setting('enable_external_access') AS external, "
        "current_setting('autoload_known_extensions') AS autoload, "
        "current_setting('threads') AS threads, value FROM sample",
        tables={"sample": pa.table({"value": [12]})},
    ).to_pylist()[0]
    assert row == {"external": False, "autoload": False, "threads": 2, "value": 12}
    (tmp_path / "input/data/0/sample.jsonl").write_bytes(b'{"value":20}\n')
    with pytest.raises(AnalysisError, match="integrity mismatch"):
        ctx.load_dataset("sample")
    assert not (tmp_path / "escaped.json").exists()
    with pytest.raises(AnalysisError):
        ctx.write_result({}, path="output/../escaped.json")
