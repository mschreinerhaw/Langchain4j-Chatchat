from datetime import date
from decimal import Decimal
from io import BytesIO
from concurrent.futures import ThreadPoolExecutor

import openpyxl
import polars as pl
import pytest

from analysis_sdk import AnalysisError
from analysis_sdk.excel import _cached_sheet
from test_context import native_catalog
from test_files import mount


def test_scan(tmp_path):
    frame = pl.DataFrame({"k": ["01", "01", "02"], "v": [Decimal("1.20"), None, Decimal("2.30")],
                          "day": [date(2023, 4, 1)]*3})
    buf = BytesIO()
    frame.write_parquet(buf)
    ctx = native_catalog(tmp_path, [("wide", "parquet", "PARQUET", buf.getvalue(), 3, "DELIVERED_SNAPSHOT")])
    plan = ctx.scan_dataset("wide")
    assert plan.collect().equals(ctx.load_dataset("wide"))
    assert ctx.dataset_profile("wide") == ctx.profile(frame)
    with pytest.raises(AnalysisError):
        ctx.scan_dataset("wide", required_fields=["absent"])
    (tmp_path/ctx.dataset("wide").path).write_bytes(b"changed")
    assert plan.filter(pl.col("k") == "01").select("v").collect().height == 2
    with pytest.raises(AnalysisError):
        ctx.scan_dataset("wide")


def test_row_guard(tmp_path):
    buf = BytesIO()
    pl.DataFrame({"k": ["01"]}).write_parquet(buf)
    ctx = native_catalog(tmp_path, [("wide", "parquet", "PARQUET", buf.getvalue(), 3, "DELIVERED_SNAPSHOT")])
    with pytest.raises(AnalysisError, match="row count"):
        ctx.scan_dataset("wide")


@pytest.mark.parametrize("variant", ["normal", "formula", "hidden", "merged", "error"])
def test_sheet(tmp_path, variant):
    book = openpyxl.Workbook()
    sheet = book.active
    book.create_sheet("visible")
    sheet.append(["title"])
    sheet.append(["id","amount"])
    sheet.append(["01", {"formula":"=1+1","error":"#DIV/0!"}.get(variant, 2.5)])
    if variant == "hidden":
        sheet.sheet_state = "hidden"
    if variant == "merged":
        sheet.merge_cells("A1:B1")
    buf = BytesIO()
    book.save(buf)
    mount(tmp_path, {"input/x.xlsx":buf.getvalue()})
    def read(_):
        stats = {}
        frame = _cached_sheet("x.xlsx", "Sheet", 2, tmp_path, stats)
        assert frame["id"].item() == "01"
        return stats["hit"]
    with ThreadPoolExecutor(2) as pool:
        assert sum(pool.map(read, range(2))) == int(variant == "normal")
    (tmp_path/"input/x.xlsx").write_bytes(b"changed")
    with pytest.raises(AnalysisError):
        read(None)


def test_direct_replay_and_concurrent_publish(tmp_path):
    from analysis_sdk.__main__ import execute_query
    ctx = native_catalog(tmp_path, [("sample", "csv", "CSV", b"v\n2\n", 1, "DELIVERED_SNAPSHOT")])
    q = dict(sql="select v from x", tables={"x": "sample"})
    first = execute_query(ctx, q, direct=True)
    assert execute_query(ctx, q, direct=True)["outputs"] == first["outputs"]
    changed = dict(q, sql="select v + 1 from x")
    with pytest.raises(AnalysisError):
        execute_query(ctx, dict(changed, resultPath=first["outputs"][0]["path"]), direct=True)
    assert execute_query(ctx, changed, direct=True)["outputs"] != first["outputs"]
    with ThreadPoolExecutor(max_workers=3) as pool:
        paths = list(pool.map(lambda _: ctx.write_result([1], exclusive=True), range(6)))
    assert len(set(paths)) == 1
    with pytest.raises(AnalysisError):
        ctx.write_result([2], exclusive=True)
    ctx.write_result([2])  # The legacy SDK keeps its replacement semantics.


@pytest.mark.parametrize("count", [1_000_000, 10_000_000])
def test_large_parquet_lazy_aggregate(tmp_path, count):
    from analysis_sdk import tables
    import pyarrow as pa
    import pyarrow.parquet as pq
    buf = BytesIO()
    batch = pa.table({"seq": pa.array(range(10000), type=pa.int32())})
    with pq.ParquetWriter(buf, batch.schema) as writer:
        for _ in range(count // 10000):
            writer.write_table(batch)
    mount(tmp_path, {"input/data/0/sample.parquet": buf.getvalue()})
    plan = tables.scan("t1", workspace=tmp_path)
    assert plan.filter(pl.col("seq") == 9876).select(pl.len()).collect().item() == count // 10000


def test_query_projection_and_self_join(tmp_path):
    import pyarrow as pa
    import pyarrow.parquet as pq
    from analysis_sdk import tables
    buf = BytesIO()
    pq.write_table(pa.table({"k": range(100000), "extra": range(100000)}), buf)
    # Intentionally unreadable second column. Its pages must never be decoded.
    offset = pq.ParquetFile(buf).metadata.row_group(0).column(1).dictionary_page_offset
    raw = bytearray(buf.getvalue())
    raw[offset:offset+10] = bytes(10)
    ctx = native_catalog(tmp_path, [("wide", "parquet", "PARQUET", bytes(raw), 100000, "DELIVERED_SNAPSHOT")])
    fetch, evidence = tables.prepare_table(ctx, "wide")
    frame = fetch()
    assert evidence["reader"] == "parquet_scan"
    assert ctx.query("select sum(a.k) from t a join t b using(k) where a.k < 4",
                     tables={"t": frame}).column(0)[0].as_py() == 6
    with pytest.raises(AnalysisError):
        ctx.query("select sum(extra) from t", tables={"t": frame})


@pytest.mark.parametrize("kind,raw,rows", [
    ("CSV", b"k;v\n" + b"1;2\n" * 17000, 17000),
    ("JSONL", b'{"k":1,"v":2.00}\n' * 5000, 5000),
])
def test_adaptive_batches(tmp_path, monkeypatch, kind, raw, rows):
    from analysis_sdk import tables
    ctx = native_catalog(tmp_path, [("data", kind.lower(), kind, raw, rows, "DELIVERED_SNAPSHOT")])
    monkeypatch.setattr(tables, "LIMIT", 1024)
    fetch, evidence = tables.prepare_table(ctx, "data")
    result = ctx.query("select sum(v) from t", tables={"t": fetch()})
    assert result.column(0)[0].as_py() == rows * 2
    assert evidence["reader"] == "batched_parquet"
    if kind == "JSONL":
        assert result.column(0)[0].as_py().as_tuple().exponent == -2


def test_batch_drift_and_storage_guard(tmp_path, monkeypatch):
    from analysis_sdk import tables
    from analysis_sdk.engine import _BatchSource
    import pyarrow as pa
    raw = b'{"n":1}\n' * 4096 + b'{"n":1,"newcol":42}\n'
    ctx = native_catalog(tmp_path, [("data", "jsonl", "JSONL", raw, 4097, "DELIVERED_SNAPSHOT")])
    monkeypatch.setattr(tables, "LIMIT", 1024)
    fetch, evidence = tables.prepare_table(ctx, "data")
    assert ctx.query("select max(newcol) from t", tables={"t": fetch()}).column(0)[0].as_py() == 42
    assert evidence["reader"] == "arrow_compat"
    batch = _BatchSource(lambda: iter([pa.table({"v": [1]})]), 1, {}, None)
    with pytest.raises(AnalysisError, match="RESOURCE_LIMIT"):
        batch.stage(tmp_path / "small.parquet", 2)


def test_stream_sheet_and_remount_parquet(tmp_path):
    from analysis_sdk import tables
    from analysis_sdk.__main__ import execute_query
    book = openpyxl.Workbook(write_only=True)
    sheet = book.create_sheet("Data")
    sheet.append(["id", "v", "formula"])
    for i in range(51000):
        sheet.append([i, i % 5, "=1+2"])
    buf = BytesIO()
    book.save(buf)
    mount(tmp_path, {"input/x.xlsx": buf.getvalue()})
    ctx, _ = tables._catalog(tmp_path, documents=True)
    ref = tables.inventory(tmp_path)["input/x.xlsx"] + ":1:Data"
    payload = dict(tables={"t": ref}, sql="select v, count(*) as n, count(formula) as nf from t group by v order by v",
                   resultPath="output/result/derived.parquet")
    out = execute_query(ctx, payload, direct=True)
    assert out["inputs"][0]["reader"] == "excel_stream"
    assert out["inputs"][0]["rowCount"] == 51000
    assert out["resultFormat"] == "parquet" and "dashboardInputs" not in out
    target = tmp_path / out["resultRef"]["path"]
    later = tmp_path / "later"
    mount(later, {"input/derived.parquet": target.read_bytes()})
    totals = tables.sql("select sum(n), sum(nf) from t1", workspace=later)
    assert totals.row(0) == (51000, 0)
    with pytest.raises(AnalysisError):
        tables.read_table(ref, workspace=later)
    (later / "input/derived.parquet").write_bytes(b"stale")
    with pytest.raises(AnalysisError):
        tables.sql("select * from t1", workspace=later)
