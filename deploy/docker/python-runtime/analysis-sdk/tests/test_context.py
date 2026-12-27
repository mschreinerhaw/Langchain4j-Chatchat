from decimal import Decimal
from hashlib import sha256
from io import BytesIO
import json
import subprocess
import sys

import polars as pl
import pyarrow as pa
import pytest

from analysis_sdk import AnalysisContext, AnalysisError
from analysis_sdk.__main__ import run_query
from analysis_sdk.evidence import Question, inspect_evidence
from analysis_sdk.bound_results import SCHEMA, validate_delivery
from analysis_sdk.native_evidence import summarize


def test_signed_engine_limits(monkeypatch):
    from analysis_sdk.engine import query
    from analysis_sdk import AnalysisError
    import pytest

    for key, value in (("THREADS", "1"), ("MEMORY_MIB", "64"), ("TEMP_MIB", "8")):
        monkeypatch.setenv("ANALYSIS_DUCK_" + key, value)
    row = query("select current_setting('threads') as n, current_setting('memory_limit') as mem, "
                "current_setting('async_threads') as io_threads, current_setting('max_temp_directory_size') as tmp", tables={}).to_pylist()[0]
    assert row["n"] == row["io_threads"] == 1
    assert float(row["mem"].split()[0]) <= 64
    assert float(row["tmp"].split()[0]) <= 8
    monkeypatch.setenv("ANALYSIS_DUCK_THREADS", "0")
    with pytest.raises(AnalysisError, match="Invalid DuckDB allocation"):
        query("select 1", tables={})


def test_query_reuse_eligibility_and_sql_repair():
    from analysis_sdk.engine import reusable_select, query

    assert reusable_select("select count(*), sum(n) from t where n > ?", {"t"})
    facts = {}
    assert reusable_select("select k,sum(n) as total from t where n>7 group by k limit 2", {"t"}, facts)
    assert facts == {"grouped": True, "outerFilter": True, "limited": True, "functionsByIndex": {"1": "sum"},
                     "source": "t", "groupKeys": ["k"], "operandsByIndex": {"1": "n"}}
    assert reusable_select("WITH a AS (SELECT replace(k, ' ', '') || 'x' AS v FROM t) SELECT v FROM a UNION ALL SELECT k FROM t", {"t"})
    for sql in ("select k || random() from t", "select k || other.key from other", "select random() from t", "select current_timestamp", "select uuid()",
                "select * from t using sample 1 rows", "select * from other", "select 1; select 2"):
        assert not reusable_select(sql, {"t"}), sql
    for sql, hint in (("select wrong from t", "aliases"), ("select n as from t", "caret"),
                      ("select (select n from t)", "IN/EXISTS")):
        with pytest.raises(AnalysisError) as exc:
            query(sql, tables={"t": pa.table({"n": [1, 2]})})
        assert hint in exc.value.detail
        assert "scalar_subquery_error_on_multiple_rows" not in exc.value.detail


def native_catalog(root, snapshots, *, semantics=None):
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
                        "inputStatus": status, "semantics": (semantics or {}).get(name, {})})
    deliver("input/data/99/data-supply-manifest.json", json.dumps(
        {"schemaVersion": "native-data-supply-inventory.v1", "datasets": entries}
    ).encode())
    (root / "input/manifest.json").write_text(json.dumps({
        "schemaVersion": "coding_node_input.v1", "inputSnapshotVersion": "snapshot-1", "files": files
    }), encoding="utf-8")
    return AnalysisContext.from_task(root)


def test_wide_snapshot_last_column_remains_queryable(tmp_path):
    from analysis_sdk.__main__ import execute_query
    rows = [{f"col{i}": i * factor for i in range(600)} for factor in (1, 2)]
    payload = "".join(json.dumps(row) + "\n" for row in rows).encode()
    ctx = native_catalog(tmp_path, [("wide", "jsonl", "JSON_LINES", payload, 2, "DELIVERED_SNAPSHOT")])
    assert ctx.dataset_profile("wide")["fields"][-1]["name"] == "col599"
    result = execute_query(ctx, {"tables": {"w": "wide"},
                                 "sql": "SELECT CAST(sum(col599) AS BIGINT) AS total FROM w"}, direct=True)
    assert result["preview"] == [{"total": 1797}]


def test_evidence_binds_snapshot_and_checks_declared_constraints(tmp_path):
    semantics = {"sample": {"declarations": {"sourceTemplateId": "billing",
        "timeStart": "2026-01-01T00:00:00Z", "timeEnd": "2026-02-01T00:00:00Z"},
        "source": {"assetVersion": "asset-release"}, "acquisition": {"releaseId": "template-release"},
        "fields": {"volume": {"semanticStatus": "DECLARED", "observationStatus": "OBSERVED",
            "physicalType": {"typeName": "DECIMAL"}, "declaration": {"statisticKind": "INTERVAL", "unit": "m3",
                "timeScope": "INTERVAL", "description": "Meter volume"}},
            "layout": {"semanticStatus": "DECLARED", "declaration": {"versionKind": "SCHEMA"}},
            "counter": {"semanticStatus": "DECLARED", "declaration": {"statisticKind": "COUNTER"}}}}}
    ctx = native_catalog(tmp_path, [("sample", "jsonl", "JSONL", b'{"volume":18}\n', 1, "DELIVERED_SNAPSHOT"),
                                     ("empty", "jsonl", "JSONL", b"", 0, "VERIFIED_EMPTY_SNAPSHOT")], semantics=semantics)

    def question(field="volume", dataset="sample", **requirements):
        source = {"datasetReference": dataset, "fieldName": field}
        if "evidenceReference" in requirements:
            source["evidenceReference"] = requirements.pop("evidenceReference")
        return Question.model_validate({"questionId": "q1", "targetConcept": "consumption", "candidateSources": [source],
                                        **requirements})

    def check(item, previous=None):
        return inspect_evidence(ctx, item, previous)["candidateSources"][0]

    covered = question(targetStatisticType="INTERVAL", targetUnit="m3", targetTimeScope="INTERVAL",
                       targetTimeStart="2026-01-02T00:00:00+01:00", targetTimeEnd="2026-01-31T23:00:00Z")
    verified = check(covered)
    assert verified["evidenceStatus"] == "MATCH"
    assert verified["evidenceReference"] == f"dataset://{ctx.dataset('sample').sha256}#snapshot"
    assert verified["sourceVersion"] == "asset-release" and verified["templateVersion"] == "template-release"
    assert verified["physicalType"] == {"typeName": "DECIMAL"}
    assert check(question("counter", targetStatisticType="GAUGE"))["checks"] == {"statisticType": "MISMATCH"}
    assert check(question("layout", targetVersionKind="DATABASE_PRODUCT"))["checks"] == {"versionKind": "MISMATCH"}
    assert check(question(targetTimeScope="REALTIME"))["evidenceStatus"] == "MISMATCH"
    assert check(question(targetUnit="litres"))["evidenceStatus"] == "MISMATCH"
    assert check(question(targetTimeStart="2025-12-30T00:00:00Z", targetTimeEnd="2026-01-02T00:00:00Z"))[
        "evidenceStatus"] == "MISMATCH"
    forged = check(question(targetUnit="m3", evidenceReference="evidence://fabricated"))
    assert forged["evidenceReference"] is None and forged["diagnostics"] == ["EVIDENCE_REFERENCE_NOT_BOUND"]
    absent = question("unavailable", targetStatisticType="GAUGE")
    unresolved = check(absent, absent.model_copy(update={"questionId": "q-old"}))
    assert unresolved["evidenceStatus"] == "UNKNOWN"
    assert any(message.startswith("UNCHANGED_UNRESOLVED_EVIDENCE:") for message in unresolved["diagnostics"])
    empty = check(question(None, "empty", targetStatisticType="SNAPSHOT"))
    assert empty["nullState"] == "VERIFIED_EMPTY" and empty["evidenceStatus"] == "UNKNOWN"
    unbound = AnalysisContext(tmp_path, {"sample": ctx.dataset("sample")}, {}, {}, "snapshot-1", {})
    assert inspect_evidence(unbound, covered)["candidateSources"][0]["diagnostics"] == ["SOURCE_NOT_VERIFIED"]
    (tmp_path / ctx.dataset("sample").path).write_bytes(b'{"volume":19}\n')
    assert check(covered)["diagnostics"] == ["SOURCE_NOT_VERIFIED"]


def test_bound_metrics_require_verified_inputs_and_match_report_values(tmp_path):
    sampled = "2026-01-04T10:00:00Z"
    ctx = native_catalog(tmp_path, [
        ("sample", "jsonl", "JSONL", b'{"reading":4,"total":19,"layout":"v1","undocumented":9}\n', 1, "DELIVERED_SNAPSHOT"),
        ("empty", "jsonl", "JSONL", b"", 0, "VERIFIED_EMPTY_SNAPSHOT"),
    ], semantics={
        "sample": {"fields": {
            "reading": {"semanticStatus": "DECLARED", "declaration": {"statisticKind": "GAUGE",
                "timeScope": "CURRENT", "unit": "count", "sampledAt": sampled}},
            "total": {"semanticStatus": "DECLARED", "declaration": {"statisticKind": "COUNTER",
                "timeScope": "CUMULATIVE", "unit": "count", "sampledAt": sampled}},
            "layout": {"semanticStatus": "DECLARED", "declaration": {"versionKind": "SCHEMA", "sampledAt": sampled}},
        }},
        "empty": {"declarations": {"statisticKind": "SNAPSHOT", "timeScope": "SNAPSHOT",
                                   "unit": "count", "sampledAt": sampled}},
    })
    (tmp_path / "output").mkdir()

    def artifact(path, kind, data):
        (tmp_path / path).write_bytes(data)
        return {"type": kind, "path": path, "size": len(data), "sha256": sha256(data).hexdigest()}

    def verified(name, dataset, value, **attributes):
        digest = ctx.dataset(dataset).sha256
        return {"metricId": name, "metricDescription": name, "status": "VERIFIED",
                "valueType": "integer", "value": value, "sourceDataset": dataset, "sourceSnapshotHash": digest,
                "evidenceReferences": [f"dataset://{digest}#snapshot"], "sampleTime": sampled, **attributes}

    reading = verified("reading", "sample", 4, sourceField="reading", statisticType="GAUGE",
                       timeScope="CURRENT", unit="count", calculation="FIELD_VALUE")
    empty = verified("empty", "empty", 0, statisticType="SNAPSHOT", timeScope="SNAPSHOT",
                     unit="count", calculation="ROW_COUNT")
    unknown = {"metricId": "unknown", "metricDescription": "Unknown meaning", "status": "SEMANTIC_UNKNOWN",
               "value": None, "valueType": None, "missingReason": "No declaration"}

    def receipt(metric):
        candidate = {"datasetReference": metric["sourceDataset"]}
        if "sourceField" in metric:
            candidate["fieldName"] = metric["sourceField"]
        req = {"questionId": metric["metricId"], "targetConcept": metric["metricDescription"], "candidateSources": [candidate]}
        for key, target in (("statisticType", "targetStatisticType"), ("versionType", "targetVersionKind"),
                            ("timeScope", "targetTimeScope"), ("unit", "targetUnit")):
            if key in metric:
                req[target] = metric[key]
        return {"request": req, "result": summarize(inspect_evidence(ctx, Question.model_validate(req)))}

    def validate(rows, receipts=(), html=None):
        result = {"schemaVersion": SCHEMA, "metrics": rows}
        paths = [artifact("output/result.json", "RESULT", json.dumps(result).encode())]
        if html is not None:
            paths.append(artifact("output/report.html", "REPORT", html.encode()))
        return validate_delivery(ctx, paths, receipts, required=True)

    html = ('<span data-metric-id="reading" data-metric-status="VERIFIED">4</span>'
            '<span data-metric-id="empty" data-metric-status="VERIFIED">0</span>'
            '<span data-metric-id="unknown" data-metric-status="SEMANTIC_UNKNOWN">&mdash;</span>')
    valid = validate([reading, empty, unknown], [receipt(reading), receipt(empty)], html)
    assert valid == {"status": "PASSED", "metricCount": 3, "verifiedMetrics": 2, "findings": []}
    cases = [
        (reading, (), "TRUSTED_TOOL_CHECK_MISSING"),
        (reading | {"value": 5}, [receipt(reading)], "COMPUTED_VALUE_MISMATCH"),
        (reading | {"sourceField": "total"}, [receipt(reading)], "SOURCE_MISMATCH"),
        (reading | {"sourceField": "undocumented"}, [receipt(reading)], "SEMANTIC_UNKNOWN"),
        (reading | {"evidenceReferences": ["evidence://forged"]}, [receipt(reading)], "REFERENCE_UNVERIFIED"),
        (unknown | {"value": 0}, (), "INVALID_RESULT_CONTRACT"),
    ]
    wrong_version = verified("version", "sample", "v1", versionType="DATABASE_PRODUCT", sourceField="layout",
                             calculation="FIELD_VALUE") | {"valueType": "string"}
    cases.append((wrong_version, [receipt(wrong_version)], "SOURCE_MISMATCH"))
    for candidate, receipts, code in cases:
        assert any(finding["code"] == code for finding in validate([candidate], receipts)["findings"])
    invalid = validate([reading | {"calculation": "PRIVATE_DIAGNOSTIC_INPUT"}])
    assert invalid["findings"][0] == {"path": "output/result.json", "metricId": "$",
                                     "metricIndex": 0, "field": "calculation", "code": "INVALID_RESULT_CONTRACT"}
    assert "PRIVATE_DIAGNOSTIC_INPUT" not in json.dumps(invalid)
    damaged = validate([reading, empty, unknown], [receipt(reading), receipt(empty)],
                       html.replace("&mdash;", "0"))
    assert damaged["findings"][0]["code"] == "REPORT_METRIC_VALUE_MISMATCH"
    legacy = {"metrics": {"reading": {"value": 4, "scope": "current", "unit": "count"}}}
    result_path = "output/result.json"
    legacy_file = artifact(result_path, "RESULT", json.dumps(legacy).encode())
    assert validate_delivery(ctx, [legacy_file], [])["status"] == "NOT_APPLICABLE"
    assert validate_delivery(ctx, [legacy_file], [], required=True)["findings"][0]["code"] == "BOUND_RESULTS_REQUIRED"
    legacy["evidenceBoundResults"] = {"schemaVersion": SCHEMA,
                                     "metrics": [reading | {"resultPointer": "/metrics/reading"}]}
    bound_file = artifact(result_path, "RESULT", json.dumps(legacy).encode())
    assert validate_delivery(ctx, [bound_file], [receipt(reading)], required=True)["status"] == "PASSED"
    legacy["metrics"]["another"] = {"value": 0}
    unbound_file = artifact(result_path, "RESULT", json.dumps(legacy).encode())
    assert validate_delivery(ctx, [unbound_file], [receipt(reading)])["findings"][0]["code"] == "UNBOUND_RESULT_PROJECTION"
    from analysis_sdk.bound_results import preflight, result_contract
    assert "FIELD_VALUE" in json.dumps(result_contract())
    malformed = {"schemaVersion": SCHEMA, "metrics": [
        reading | {"calculation": "FIELD_VALUE_SUM", "status": "UNRESOLVED"}]}
    assert {item["field"] for item in preflight(malformed)["findings"]} == {"calculation", "status"}
    assert preflight({"schemaVersion": SCHEMA[:-1] + "9", "metrics": [reading]})["status"] == "FAILED"
    assert preflight({"schemaVersion": SCHEMA, "metrics": [unknown]})["status"] == "SHAPE_VALID"
    broken_pointer = {"schemaVersion": SCHEMA, "metrics": [reading | {"resultPointer": "/metrics/reading"}]}
    assert preflight(broken_pointer)["findings"][0]["code"] == "INVALID_RESULT_POINTER"

    ctx.result_schema["x-evidence-targets"] = {
        "reading": {"statisticType": "GAUGE", "timeScope": "CURRENT"},
        "unknown": {"statisticType": "GAUGE"},
    }
    cumulative = reading | {"sourceField": "total", "statisticType": "COUNTER",
                            "timeScope": "CUMULATIVE", "value": 24}
    assert any(finding["code"] == "SOURCE_MISMATCH"
               for finding in validate([cumulative, unknown], [receipt(cumulative)])["findings"])
    partial_files = [
        artifact("output/reading.json", "RESULT", json.dumps({"schemaVersion": SCHEMA, "metrics": [reading]}).encode()),
        artifact("output/unknown.json", "RESULT", json.dumps({"schemaVersion": SCHEMA, "metrics": [unknown]}).encode()),
    ]
    assert validate_delivery(ctx, partial_files, [receipt(reading)])["status"] == "PASSED"
    assert validate_delivery(ctx, partial_files[:1], [receipt(reading)])["findings"][-1]["code"] == "TARGET_METRIC_MISSING"
    del ctx.result_schema["x-evidence-targets"]
    (tmp_path / ctx.dataset("sample").path).write_bytes(b'{"reading":5}\n')
    assert validate([reading], [receipt(empty)])["findings"][0]["code"] == "REFERENCE_UNVERIFIED"


def test_evidence_cli_keeps_declarations_private_and_signals_repeated_candidate(tmp_path):
    native_catalog(tmp_path, [("sample", "jsonl", "JSONL", b'{"value":18}\n', 1, "DELIVERED_SNAPSHOT")],
                   semantics={"sample": {"fields": {"value": {"semanticStatus": "DECLARED",
                       "declaration": {"statisticKind": "COUNTER", "description": "Private producer wording"}}}}})
    work = tmp_path / "work"
    work.mkdir()
    request = {"questionId": "q1", "targetConcept": "rainfall reading", "targetStatisticType": "GAUGE",
               "candidateSources": [{"datasetReference": "sample", "fieldName": "value"}]}
    (work / "request.json").write_text(json.dumps(request), encoding="utf-8")

    def execute(*args):
        result = subprocess.run([sys.executable, "-I", "-B", "-m", "analysis_sdk.evidence", "--request",
                                 "work/request.json", *args], cwd=tmp_path, capture_output=True, timeout=30)
        assert not result.stdout and not result.stderr
        return result.returncode

    assert execute() == 3
    assert execute("--previous", "work/request.json") == 5
    receipt = json.loads((work / "evidence-check.json").read_bytes())["candidateSources"][0]
    assert receipt["declaredSemantic"] == "Private producer wording"
    assert receipt["evidenceStatus"] == "MISMATCH"
    request["targetStatisticType"] = "COUNTER"
    (work / "request.json").write_text(json.dumps(request), encoding="utf-8")
    assert execute() == 0
    request["candidateSources"][0]["fieldName"] = "unknown"
    (work / "request.json").write_text(json.dumps(request), encoding="utf-8")
    assert execute() == 4


def test_evidence_native_adapter_preserves_status_without_disclosing_values(tmp_path):
    native_catalog(tmp_path, [("sample", "jsonl", "JSONL", b'{"value":"PROTECTED_VALUE"}\n', 1,
                               "DELIVERED_SNAPSHOT")])
    manifest = tmp_path / "input/manifest.json"
    digest = sha256(manifest.read_bytes()).hexdigest()
    request = {"questionId": "new", "targetConcept": "Current inventory", "targetStatisticType": "GAUGE",
               "candidateSources": [{"datasetReference": "sample", "fieldName": "value",
                                     "selectionReason": "PRIVATE_REASON"}]}

    def execute(hash_value=digest, previous=None):
        return subprocess.run([sys.executable, "-I", "-B", "-m", "analysis_sdk.native_evidence",
                               "--manifest-sha256", hash_value,
                               "--catalog", "input/data/99/data-supply-manifest.json"],
                              input=json.dumps({"request": request, "previous": previous}).encode(),
                              cwd=tmp_path, capture_output=True, timeout=30)

    accepted = execute(previous=request | {"questionId": "old"})
    assert accepted.returncode == 0
    assert b"PROTECTED_VALUE" not in accepted.stdout and b"PRIVATE_REASON" not in accepted.stdout
    result = json.loads(accepted.stdout)
    assert result["status"] == "UNKNOWN"
    assert result["candidates"][0]["reasonCode"] == "UNCHANGED_UNRESOLVED_EVIDENCE"
    assert result["candidates"][0]["nextAction"] == "CHANGE_SOURCE_OR_REPORT_INSUFFICIENCY"
    wrong_manifest = execute("f" * 64)
    assert wrong_manifest.returncode == 3 and not wrong_manifest.stdout
    request["candidateSources"][0]["evidenceReference"] = "dataset://" + "f" * 64 + "#snapshot"
    rejected = json.loads(execute().stdout)["candidates"][0]
    assert rejected["reasonCode"] == "REFERENCE_REJECTED" and rejected["evidenceId"] is None
    assert rejected["nextAction"] == "OMIT_UNRECOGNIZED_REFERENCE_AND_RECHECK"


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


def test_integrity_and_query_configuration(tmp_path, monkeypatch):
    # Exercise the legacy unsigned SDK default even on a budgeted Worker.
    monkeypatch.delenv("ANALYSIS_DUCK_THREADS", raising=False)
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


def test_query_request_joins_verified_inputs_and_enforces_output_limit(tmp_path):
    ctx = native_catalog(tmp_path, [
        ("sample", "jsonl", "JSONL", b'{"value":12}\n{"value":20}\n', 2, "DELIVERED_SNAPSHOT"),
        ("empty", "jsonl", "JSONL", b"", 0, "VERIFIED_EMPTY_SNAPSHOT"),
    ])
    work = tmp_path / "work"
    work.mkdir()
    request_path = work / "query.json"
    request = {"sql": "SELECT (sum(value) + (SELECT count(*) FROM empty_source))::BIGINT AS total FROM source",
               "tables": {"source": "sample", "empty_source": "empty"},
               "reportPath": "output/report/query.md", "maxRows": 1}
    request_path.write_text(json.dumps(request), encoding="utf-8")
    receipt = run_query(ctx, "work/query.json")
    assert receipt["rows"] == 1
    assert receipt["inputs"][0]["inputSnapshotVersion"] == "snapshot-1"
    for output in receipt["outputs"]:
        assert output["sha256"] == sha256((tmp_path / output["path"]).read_bytes()).hexdigest()
    assert json.loads((tmp_path / "output/result/query.json").read_bytes()) == [{"total": 32}]
    request["sql"] = "SELECT value FROM source"
    request_path.write_text(json.dumps(request), encoding="utf-8")
    with pytest.raises(AnalysisError, match="output exceeds"):
        run_query(ctx, "work/query.json")
    request["sql"] = "SELECT * FROM read_csv('/etc/passwd')"
    request_path.write_text(json.dumps(request), encoding="utf-8")
    with pytest.raises(AnalysisError, match="SQL_EXECUTION_ERROR"):
        run_query(ctx, "work/query.json")


def test_read_table_and_query_preview(tmp_path):
    from analysis_sdk import read_table, query, tables
    from analysis_sdk.__main__ import execute_query

    ctx = native_catalog(tmp_path, [
        ("events", "jsonl", "JSON_LINES", b'{"k":1,"v":2}\n{"k":2,"v":4}\n', 2, "DELIVERED_SNAPSHOT"),
        ("labels", "json", "JSON", b'[{"k":1,"w":3},{"k":2,"w":4}]', 2, "DELIVERED_SNAPSHOT"),
    ])
    ref = tables.inventory(tmp_path)["input/data/0/events.jsonl"]
    df = read_table(ref, workspace=tmp_path)
    assert isinstance(df, pl.DataFrame)
    other = read_table("labels", workspace=tmp_path)
    sql = "SELECT CAST(sum(v*w) AS BIGINT) AS n FROM a JOIN b USING(k)"
    assert query(sql, tables={"a": df, "b": other}).to_pylist() == [{"n": 22}]
    request = {"tables": {"a": ref, "b": "labels"}, "sql": sql}
    result = execute_query(ctx, request, direct=True)
    assert result["previewComplete"] and result["preview"] == [{"n": 22}]
    assert result["preview"] == json.loads((tmp_path / result["resultRef"]["path"]).read_text())
    request.update(sql="SELECT v FROM a CROSS JOIN b ORDER BY v", resultFormat="arrays")
    compact = execute_query(ctx, request, direct=True)
    assert compact["preview"] == [[2], [2], [4], [4]] and compact["previewComplete"]
    request.update(sql="SELECT v,repeat('x',270) FROM a CROSS JOIN b ORDER BY v")
    complete = execute_query(ctx, request, direct=True)
    assert complete["previewComplete"] and len(complete["preview"]) == 4
    request.update(sql="SELECT repeat('中', 80) FROM a CROSS JOIN b CROSS JOIN b b2 CROSS JOIN b b3 CROSS JOIN b b4 CROSS JOIN b b5")
    limited = execute_query(ctx, request, direct=True)
    assert not limited["previewComplete"] and 3 < len(limited["preview"]) < limited["rows"]
    assert len(json.dumps(limited, ensure_ascii=False).encode()) <= 8192
    request.update(sql="SELECT repeat('x', 9000) AS item FROM a")
    assert "preview" not in execute_query(ctx, request, direct=True)
    for invalid in ("../events.jsonl", ref + "x", ""):
        with pytest.raises(AnalysisError):
            read_table(invalid, workspace=tmp_path)
    (tmp_path / "input/data/0/events.jsonl").write_bytes(b"changed")
    with pytest.raises(AnalysisError):
        read_table(ref, workspace=tmp_path)


def test_text_queries_keep_intermediate_files_private(tmp_path, monkeypatch):
    from analysis_sdk.__main__ import execute_query

    ctx = native_catalog(tmp_path, [
        ("sample", "csv", "CSV", b"n\n1\n2\n", 2, "DELIVERED_SNAPSHOT"),
    ])
    monkeypatch.setenv("SDK_TEXT_ANALYSIS", "1")
    q = {"tables": {"t": "sample"}, "sql": "SELECT count(*) AS n FROM t"}
    first = execute_query(ctx, q, direct=True)
    assert first["scratch"] and "dashboardInputs" not in first
    assert first["preview"] == [{"n": 2}]
    assert first["resultRef"]["path"].startswith("work/analysis/exploration/")
    assert execute_query(ctx, dict(q, resultFormat="arrays"), direct=True)["preview"] == [[2]]
    assert not (tmp_path / "output").exists()
    explicit = execute_query(ctx, dict(q, resultPath="output/result/requested.json"), direct=True)
    assert explicit["dashboardInputs"]["rowsFile"] == "output/result/requested.json"
    repeat = execute_query(ctx, dict(q, resultPath="output/result/requested.json"), direct=True)
    assert repeat["resultRef"] == explicit["resultRef"]
    with pytest.raises(AnalysisError):
        execute_query(ctx, dict(q, sql="SELECT 3 AS n", resultPath="output/result/requested.json"), direct=True)


def test_scalar_checks_detect_fanout_without_truncating_totals():
    from analysis_sdk import query

    frames = {"a": pl.DataFrame({"i": range(40)}), "b": pl.DataFrame({"j": range(30)})}
    checks = "SELECT (SELECT count(*) FROM a) AS na, (SELECT count(*) FROM b) AS nb"
    with pytest.raises(AnalysisError) as exc:
        query(checks + " FROM a,b", tables=frames, max_rows=1000)
    assert exc.value.code == "RESOURCE_LIMIT"
    assert "1000" in exc.value.detail and "outer FROM" in exc.value.detail
    assert query(checks, tables=frames, max_rows=1000).to_pylist() == [{"na": 40, "nb": 30}]


def test_query_when_python_thread_slots_exhausted(monkeypatch):
    import threading
    from analysis_sdk.engine import query

    def reject_thread(self):
        raise RuntimeError("can't start new thread")

    monkeypatch.setattr(threading.Thread, "start", reject_thread)
    result = query("SELECT sum(v) AS total FROM t", tables={"t": pa.table({"v": [2, 3]})}, max_rows=1)
    assert result.to_pylist() == [{"total": 5}]


def test_query_identity_and_distinct_evidence():
    from analysis_sdk.engine import reusable_select

    def signature(sql):
        fingerprint = {}
        assert reusable_select(sql, {"t"}, fingerprint=fingerprint)
        return fingerprint["sql"]

    base = "SELECT count(DISTINCT k) AS n FROM t WHERE v = 'a b'"
    assert signature(base) == signature(base.replace("SELECT ", "select   ").replace(" FROM", "\nFROM"))
    for other in (base.replace("DISTINCT ", ""), base.replace("a b", "a  b"),
                  base.replace("AS n", "AS other"), base.replace("=", "<>")):
        assert signature(base) != signature(other)
    facts = {}
    assert reusable_select(base, {"t"}, facts)
    assert facts["functionsByIndex"] == {"0": "count_distinct"}
    assert facts["operandsByIndex"] == {"0": "k"}
    assert signature(base) == signature(base.replace("count(", "count(   "))
    complex_facts = {}
    assert reusable_select("select sum(x*y), avg(x) from t", {"t"}, complex_facts)
    assert complex_facts["operandsByIndex"] == {"1": "x"}
