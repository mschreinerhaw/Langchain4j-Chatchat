"""Synthetic mounted inputs only. No service credentials or business assets."""
import io
import json
import os
import subprocess
import sys

import openpyxl
import polars as pl
import pytest

from analysis_sdk import AnalysisError, catalog, sql, tables
from test_files import mount


def inputs(root):
    book = openpyxl.Workbook()
    for i, rows in enumerate([[(1, 2), (2, 5)], [(1, 4), (1, 3)], [(2, 9)]]):
        sheet = book.active if not i else book.create_sheet()
        sheet.title = f"Sheet {i + 1}"
        sheet.append(["id", "amount"])
        for row in rows:
            sheet.append(row)
    buf = io.BytesIO()
    book.save(buf)
    mount(root, {"input/data/1/a.xlsx":buf.getvalue(),
                 "input/data/1/b.jsonl":b'{"id":1,"label":"a"}\n{"id":2,"label":"b"}\n',
                 "input/data/2/malformed.xlsx":b"invalid"})


def test_discovery(tmp_path):
    inputs(tmp_path)
    result = catalog(workspace=tmp_path)
    assert [t.get("tableName") for t in result["tables"]] == ["t1_s1", "t1_s2", "t1_s3", "t2", None]
    assert result["tables"][-1]["errorCode"]
    assert result["sharedColumns"][0]["matchedLeftToRight"] == "one-to-many"
    assert result["sharedColumns"][0]["unmatchedRows"] == [1, 0]
    assert {"column":"id", "left":"t1_s1", "right":"t2"} in result["sharedColumns"]
    assert tables.get("t1_s3", workspace=tmp_path)["amount"].sum() == 9
    assert tables.get("t2", workspace=tmp_path).height == 2


def test_queries(tmp_path):
    inputs(tmp_path)
    query = """WITH counts AS (SELECT id, sum(amount) AS total FROM T1_s2 GROUP BY id)
               SELECT label, total, a.amount FROM counts JOIN t2 USING(id) JOIN t1_s1 a USING(id)"""
    assert sql(query, workspace=tmp_path).rows() == [("a", 7, 2)]
    assert sql("SELECT count(*) AS n FROM t2 WHERE id > ?", workspace=tmp_path, parameters=[1]).item() == 1
    for statement in ["select * from t99", "select * from t1_s7", "delete from t2",
                      "select * from read_csv('unmounted.csv')", "select * from t2; select * from t2"]:
        with pytest.raises(AnalysisError):
            sql(statement, workspace=tmp_path)
    (tmp_path/"input/data/1/b.jsonl").write_bytes(b"changed")
    with pytest.raises(AnalysisError):
        sql("select * from t2", workspace=tmp_path)


def test_agent_query(tmp_path):
    inputs(tmp_path)
    (tmp_path/"output").mkdir()
    def run(args, payload=None):
        proc = subprocess.run([sys.executable, "-m", "analysis_sdk", *args],
            cwd=tmp_path, env=dict(os.environ, SDK_TABLE_REFS="1"), capture_output=True,
            text=True, input=json.dumps(payload))
        assert proc.returncode == 0, (proc.stdout, proc.stderr)
        return json.loads(proc.stdout)
    info = run([])
    assert info["tables"][0]["tableName"] == "t1_s1"
    request = {"sql":"SELECT count(*) AS n FROM t1_s2 JOIN t2 USING(id)"}
    assert run(["--query-stdin"], request)["preview"] == [{"n":2}]
    assert run(["--explore-stdin"], dict(sql="select count(*) as n from x",
        tables={"x":info["tables"][0]["tableRef"]}))["preview"] == [{"n":2}]


def test_wide_workbook_and_file_pages(tmp_path):
    book = openpyxl.Workbook()
    for i in range(18):
        sheet = book.active if not i else book.create_sheet()
        sheet.append([f"field_{j}_" + "w"*36 for j in range(16)])
        sheet.append(list(range(16)))
    buf = io.BytesIO()
    book.save(buf)
    files = {"input/0.xlsx":buf.getvalue()}
    files.update({f"input/{i}.csv":b"id,n\n1,2\n" for i in range(1,10)})
    mount(tmp_path, files)
    offset = sheet_offset = 0
    seen = []
    for _ in range(30):
        page = catalog(workspace=tmp_path, offset=offset, sheet_offset=sheet_offset)
        assert len(json.dumps(page,ensure_ascii=False).encode()) <= 5000
        seen.extend(t["tableName"] for t in page["tables"])
        if "nextOffset" not in page:
            break
        offset = page["nextOffset"]
        sheet_offset = page.get("nextSheetOffset", 0)
    assert seen == [f"t1_s{i}" for i in range(1,19)] + [f"t{i}" for i in range(2,11)]


def test_tabular_formats_and_duplicate_filenames(tmp_path):
    buf = io.BytesIO()
    pl.DataFrame({"id":[1,2]}).write_parquet(buf)
    mount(tmp_path, {"input/a/data.csv":b"id\n1\n2\n", "input/b/data.csv":b"id\n2\n3\n",
                     "input/c/data.parquet":buf.getvalue(), "input/d/data.json":b'[{"id":2}]',
                     "input/e/data.tsv":b"id\tlabel\n2\tvalue\n"})
    assert sql("SELECT label FROM t1 JOIN t2 USING(id) JOIN t3 USING(id) "
               "JOIN t4 USING(id) JOIN t5 USING(id)", workspace=tmp_path).item() == "value"
