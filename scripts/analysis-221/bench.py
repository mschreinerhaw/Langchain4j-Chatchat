"""Run separately inside the pinned worker. No model calls or customer data."""
from hashlib import sha256
import json
from pathlib import Path
import resource
from time import perf_counter_ns
from io import BytesIO
from tempfile import TemporaryDirectory

import openpyxl
import polars as pl

from analysis_sdk import read_sheet
from analysis_sdk.excel import _cached_sheet
from test_context import native_catalog
from test_files import mount

with TemporaryDirectory() as name:
    root = Path(name)
    raw = Path("/fixture/wide.parquet").read_bytes()
    ctx = native_catalog(root, [("wide", "parquet", "PARQUET", raw, 12000, "DELIVERED_SNAPSHOT")])
    start = perf_counter_ns()
    lazy = Path("/opt/runtime-os/experiments/lazy").is_file()
    frame = ctx.scan_dataset("wide") if lazy else ctx.load_dataset("wide")
    result = frame.filter(pl.col("v0") < 20).group_by("v1").agg(pl.len(),pl.col("v59").sum()).sort("v1")
    if lazy:
        print(result.explain(optimized=True)[:500])
        result = result.collect()
    print(json.dumps({"lazy":lazy,"elapsedNs":perf_counter_ns()-start, "rows":result.height,
                      "resultSha256":sha256(result.write_json().encode()).hexdigest(),
                      "scan":getattr(ctx,"scan_metrics",{}),"maxRssKiB":resource.getrusage(resource.RUSAGE_SELF).ru_maxrss}))
with TemporaryDirectory() as name:
    root = Path(name)
    book = openpyxl.Workbook()
    book.active.append(["id","amount"])
    for i in range(15000):
        book.active.append([f"{i:06}", i if i%11 else None])
    buf = BytesIO()
    book.save(buf)
    mount(root, {"input/table.xlsx":buf.getvalue()})
    for run in range(2):
        start = perf_counter_ns()
        metrics = {}
        if Path("/opt/runtime-os/experiments/excel").is_file():
            df = _cached_sheet("table.xlsx", "Sheet", 1, root, metrics)
        else:
            df = read_sheet("table.xlsx", "Sheet", workspace=root)
        assert df.height==15000 and df["id"][1]=="000001"
        assert df["amount"].sum()==sum(i for i in range(15000) if i%11)
        print(json.dumps({"read":run, "elapsedNs":perf_counter_ns()-start,
                          "resultSha256":sha256(df.write_json().encode()).hexdigest(), **metrics}))
