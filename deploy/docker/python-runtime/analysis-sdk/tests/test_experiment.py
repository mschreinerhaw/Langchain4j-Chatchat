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
