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
