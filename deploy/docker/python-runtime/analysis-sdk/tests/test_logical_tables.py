"""Synthetic mounted inputs only. No service credentials or business assets."""
from hashlib import sha256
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


def test_large_parquet_scan_pins_verified_version(tmp_path):
    buf = io.BytesIO()
    pl.DataFrame({"key":range(150000), "value":range(150000)}).write_parquet(buf)
    path = "input/data/1/large.parquet"
    mount(tmp_path, {path:buf.getvalue()})
    plan = tables.scan("t1", workspace=tmp_path).filter(pl.col("key") >= 149998).select("value")
    assert isinstance(plan, pl.LazyFrame)
    (tmp_path/path).write_bytes(b"changed")
    assert plan.collect()["value"].to_list() == [149998, 149999]
    with pytest.raises(AnalysisError):
        tables.scan("t1", workspace=tmp_path)


def test_registered_result_integrity(tmp_path, monkeypatch):
    import pyarrow as pa
    from analysis_sdk.files import _catalog
    source = "input/data/0/values.csv"
    mount(tmp_path, {source:b"n\n3\n4\n"})
    ctx, _ = _catalog(tmp_path, documents=True)
    ref = tables.inventory(tmp_path)[source]
    data = pa.table({"amount":[7]})
    path = ctx.write_result(data)
    output = dict(path="output/result/result.json", sha256=sha256(path.read_bytes()).hexdigest())
    reg = tables.register_result(ctx, data, [ref], output)
    name = reg["name"]
    monkeypatch.setenv("SDK_RESULT_TABLES", json.dumps({name:reg}))
    assert sql(f"select amount+3 as total from {name}", workspace=tmp_path).item() == 10
    assert tables.get(name, workspace=tmp_path).item() == 7
    cache = tmp_path / "work/analysis/cache" / (reg["digest"] + ".parquet")
    original = cache.read_bytes()
    cache.write_bytes(b"modified")
    with pytest.raises(AnalysisError):
        tables.get(name, workspace=tmp_path)
    cache.write_bytes(original)
    (tmp_path/source).write_bytes(b"n\n5\n6\n")
    with pytest.raises(AnalysisError):
        tables.get(name, workspace=tmp_path)


def test_observed_multiplicity_excludes_unmatched_keys(tmp_path):
    book = openpyxl.Workbook()
    left = book.active
    right = book.create_sheet()
    for sheet, keys in [(left, [1, 2, 3]), (right, [1, 2, 2, 3, 3, 3, 4, 4, 4, 4])]:
        sheet.append(["id"])
        for key in keys:
            sheet.append([key])
    buf = io.BytesIO()
    book.save(buf)
    mount(tmp_path, {"input/a.xlsx":buf.getvalue()})
    observed = catalog(workspace=tmp_path)["sharedColumns"][0]
    assert observed["matchedRowsPerKey"] == [[1, 1], [1, 3]]
    assert observed["unmatchedRows"] == [0, 4]


def test_candidate_links_across_headers(tmp_path):
    book = openpyxl.Workbook()
    for idx, values in enumerate(([1, 2, 3, 4, 5], [1, 1, 2, 3, 4, 6], [1, 2], [1, 1, 2, 3, 4, 7])):
        sheet = book.create_sheet() if idx else book.active
        sheet.append([f"key{idx}"])
        for value in values:
            sheet.append([f"private-{value}"])
    data = io.BytesIO()
    book.save(data)
    mount(tmp_path, {"input/data/0/book.xlsx": data.getvalue()})
    result = catalog(workspace=tmp_path)
    links = result["candidateLinks"]
    assert [(r["left"], r["right"]) for r in links] == [("t1_s1", "t1_s2"), ("t1_s1", "t1_s4"), ("t1_s2", "t1_s4")]
    assert links[2]["join"]["risk"] == "HIGH"
    assert links[0]["matchedDistinct"] == 4
    assert links[0]["unmatchedRows"] == [1, 1]
    assert links[0]["matchedRowsPerKey"] == [[1, 1], [1, 2]]
    assert "private-" not in json.dumps(links)


def test_exact_join_fanout_is_not_semantic_confirmation(tmp_path):
    book = openpyxl.Workbook()
    for sheet in (book.active, book.create_sheet()):
        sheet.append(["key", "day"])
        for day in range(3):
            sheet.append(["same", day])
    data = io.BytesIO()
    book.save(data)
    mount(tmp_path, {"input/data/0/book.xlsx": data.getvalue()})
    links = catalog(workspace=tmp_path)["sharedColumns"]
    assert links[0]["column"] == "key"
    assert links[0]["join"] == dict(cardinality="N:N", risk="HIGH", expectedJoinRows=9,
                                   uniqueNonblank=[False, False], matchesZeroOneMany=[[0, 0, 3], [0, 0, 3]],
                                   coverage=[1, 1], expansion=[3, 3], semanticConfirmed=False)
    assert links[1]["join"]["expectedJoinRows"] == 3
    assert links[1]["join"]["semanticConfirmed"] is False


def test_structure_warnings_use_original_rows_and_preserve_totals(tmp_path):
    book = openpyxl.Workbook()
    sheet = book.active
    sheet.append(["ID", "value"])
    sheet.append(["00001", 12])
    sheet.append([None, None])
    sheet.append(["ID", "value"])
    sheet.append(["Total", "=SUM(B2:B2)"])
    data = io.BytesIO()
    book.save(data)
    mount(tmp_path, {"input/data/0/book.xlsx": data.getvalue()})
    row = catalog(workspace=tmp_path)["tables"][0]
    findings = row["structureWarnings"]
    assert findings["possibleSummary"]["rows"] == [5]
    assert findings["formulaExcluded"]["rows"] == [5]
    assert findings["repeatedHeader"]["rows"] == [4]
    assert findings["sectionAfterBlank"]["rows"] == [4]
    assert row["columns"] == ["ID", "value"]


def test_layout_and_state(tmp_path):
    book = openpyxl.Workbook()
    sheet = book.active
    sheet.append(["Report"])
    sheet.merge_cells("A1:B1")
    sheet.append(["id", "value"])
    sheet.append(["01", 10])
    sheet.row_dimensions[3].hidden = True
    sheet.column_dimensions["B"].hidden = True
    data = io.BytesIO()
    book.save(data)
    mount(tmp_path, {"input/data/0/layout.xlsx": data.getvalue()})
    item = catalog(workspace=tmp_path)["tables"][0]
    assert item["layout"]["mergedRanges"] == ["A1:B1"]
    assert "scan" not in item
    assert item["layout"]["hiddenRows"] == ["3"]
    assert item["layout"]["hiddenColumns"] == [["2", "2"]]
    assert item["candidateHeaderRow"] == 2
    with pytest.raises(AnalysisError, match="headerRow=1.*candidateTableName"):
        sql("SELECT * FROM t1_s1", workspace=tmp_path)
    assert item["candidateTableName"] == "t1_s1_h2"
    assert item["candidateTableRef"] == tables.bindings(tmp_path, "SELECT * FROM t1_s1_h2")["t1_s1_h2"]
    sample = {"path":"input/data/0/layout.xlsx","sheets":["Sheet"],
              "headerSamples":[{"sheet":"Sheet","candidateHeaderRow":2}]}
    tables.attach_sheets(sample, tmp_path, 1)
    assert sample["headerSamples"][0]["candidateTableRef"] == item["candidateTableRef"]
    assert sample["headerSamples"][0]["tableRef"] != item["candidateTableRef"]
    assert item["candidateColumns"] == ["id", "value"]
    assert sql("SELECT sum(value) FROM t1_s1_h2", workspace=tmp_path).item() == 10
    assert tables.bindings(tmp_path, "SELECT * FROM t1_s1")["t1_s1"].endswith(":1:Sheet")
    for alias in ("t1_s1_h0", "t1_s1_h50001", "t1_s2_h2"):
        with pytest.raises(AnalysisError):
            tables.bindings(tmp_path, "SELECT * FROM " + alias)
    assert item["state"] == "PARTIAL"


def test_cross_file_composite_keys(tmp_path):
    mount(tmp_path, {"input/data/0/a.csv": b"id,day\nx,1\nx,2\nx,3\nx,\n",
                     "input/data/0/b.csv": b"key,d\nx,1\nx,2\nx,3\n"})
    one = tables.relation("t1", "t2", ["id"], ["key"], workspace=tmp_path)
    two = tables.relation("t1", "t2", ["id", "day"], ["key", "d"], workspace=tmp_path)
    assert one["join"]["expectedJoinRows"] == 12
    assert two["join"]["expectedJoinRows"] == 3
    assert two["excludedRows"] == [1, 0]
    assert not two["join"]["semanticConfirmed"]
    with pytest.raises(AnalysisError):
        tables.relation("t1", "t2", ["id"], ["key", "d"], workspace=tmp_path)


def test_catalog_reports_relation_limits(tmp_path):
    book = openpyxl.Workbook()
    for index in range(3):
        sheet = book.active if not index else book.create_sheet()
        sheet.append([f"a{i}" for i in range(4)] + [f"x{index}_{i}" for i in range(8)])
        for value in range(512):
            sheet.append([value] * 12)
    buf = io.BytesIO()
    book.save(buf)
    assert buf.tell() < 128 * 1024
    mount(tmp_path, {"input/data/0/wide.xlsx": buf.getvalue()})
    result = catalog(workspace=tmp_path)
    limits = result["tables"][0]["relationLimits"]
    assert limits["comparisonBudgetReached"]
    assert limits["comparisonLimitReached"]
    assert limits["omittedCandidates"] > 0
    assert len(result["sharedColumns"]) <= 8
    assert len(json.dumps(result, ensure_ascii=False).encode()) <= 5000


def test_key_budget_rejects_partial_verification(tmp_path):
    mount(tmp_path, {"input/data/0/data.csv": b"id\n" + b"1\n" * 100001})
    with pytest.raises(AnalysisError, match="RESOURCE_LIMIT"):
        tables.relation("t1", "t1", ["id"], ["id"], workspace=tmp_path)


def test_five_sheet_composite_price_and_multiple_refunds(tmp_path):
    book = openpyxl.Workbook()
    book.remove(book.active)
    stores = [(f"S{i:02}", ["North", "South", "West"][i % 3]) for i in range(1, 7)]
    orders = [(f"O{i:03}", stores[i % 6][0]) for i in range(1, 25)]
    items = [(order, j + 1, f"P{(i + j) % 4}", j + 1)
             for i, (order, _) in enumerate(orders) for j in range(1 + i % 3)]
    prices = [(region, f"P{i}", (k + 1) * 10 + i + 1)
              for k, region in enumerate(["North", "South", "West"]) for i in range(4)]
    refunds = [("O002", 3), ("O002", 5), ("O003", 2), ("O009", 7), ("O015", 10), ("O099", 20)]
    for title, header, rows in [
        ("门店", ["门店编号", "区域"], stores),
        ("订单", ["订单编号", "门店编号"], orders),
        ("商品明细", ["订单编号", "行号", "商品编码", "数量"], items),
        ("地区定价", ["区域", "商品编码", "单价"], prices),
        ("退款", ["原订单号", "退款金额"], refunds),
    ]:
        sheet = book.create_sheet(title)
        sheet.append(header)
        for row in rows:
            sheet.append(row)
    buffer = io.BytesIO()
    book.save(buffer)
    mount(tmp_path, {"input/data/0/five.xlsx": buffer.getvalue()})
    summary = catalog(workspace=tmp_path)
    assert summary["tableCount"] == 5
    price_key = next(c for c in summary["sharedColumns"] if c["column"] == "商品编码")
    assert price_key["join"]["expectedJoinRows"] == 144
    assert price_key["join"]["risk"] == "HIGH"
    lines = next(c for c in summary["sharedColumns"] if c["column"] == "订单编号")
    from analysis_sdk.tables import relation
    evidence = relation("t1_s5", "t1_s3", ["原订单号"], ["订单编号"], workspace=tmp_path)
    assert evidence["join"]["uniqueNonblank"] == [False, False]
    assert evidence["join"]["matchesZeroOneMany"][0] == [1, 0, 5]
    assert evidence["numericSums"]["left"]["退款金额"] == ["47", "27", "73"]
    assert lines["join"]["variableRowsPerKey"] == {"right": {"1": 8, "2": 8, "3": 8}}
    statement = """
        WITH sales AS (
          SELECT "订单编号", "区域", SUM("数量" * "单价") AS gross
          FROM t1_s2 JOIN t1_s1 USING ("门店编号") JOIN t1_s3 USING ("订单编号")
          JOIN t1_s4 USING ("区域", "商品编码") GROUP BY 1, 2
        ), refunds AS (
          SELECT "原订单号" AS "订单编号", SUM("退款金额") AS amount FROM t1_s5 GROUP BY 1
        )
        SELECT "区域", count(*), sum(gross), sum(coalesce(amount, 0))
        FROM sales LEFT JOIN refunds USING ("订单编号") GROUP BY 1 ORDER BY 1
    """
    assert sql(statement, workspace=tmp_path).rows() == [
        ("North", 8, 300, 8), ("South", 8, 1080, 19), ("West", 8, 260, 0)]


def test_scoped_cte_reuse():
    from analysis_sdk.engine import reusable_select
    assert reusable_select("WITH x AS (SELECT n FROM t), y AS (SELECT DISTINCT n FROM x) "
                           "SELECT count(*) FROM x WHERE n NOT IN (SELECT n FROM y)", {"t"})
    for statement in (
        "WITH x AS (SELECT random() FROM t) SELECT * FROM x",
        "WITH x AS (SELECT * FROM missing) SELECT * FROM x",
        "WITH x AS (SELECT * FROM x) SELECT * FROM x",
        "SELECT * FROM (WITH x AS (SELECT * FROM t) SELECT * FROM x) d JOIN x ON true",
        "WITH x AS (SELECT * FROM t) SELECT * FROM main.x",
        "WITH x AS (SELECT * FROM t) SELECT * FROM x USING SAMPLE 1 ROWS",
    ):
        assert not reusable_select(statement, {"t"}), statement


def test_set_operation_diagnostic():
    import duckdb
    from analysis_sdk.engine import diagnostic

    with duckdb.connect() as db:
        for op in ("UNION ALL", "EXCEPT", "INTERSECT"):
            with pytest.raises(duckdb.ParserException) as exc:
                db.execute(f"SELECT 1 ORDER BY 1 {op} SELECT 2")
            note = diagnostic(exc.value)
            assert "ORDER BY/LIMIT" in note and "parenthesize" in note
            db.execute(f"(SELECT 1 ORDER BY 1) {op} SELECT 2")
        with pytest.raises(duckdb.ParserException) as exc:
            db.execute("SELECT 1 +")
        assert "ORDER BY/LIMIT" not in diagnostic(exc.value)
        with pytest.raises(duckdb.BinderException) as exc:
            db.execute("SELECT a.missing FROM (SELECT 1 AS x) a")
        assert "projected by this alias" in diagnostic(exc.value)


def test_reduction_identity():
    from analysis_sdk.engine import reusable_select

    def key(sql):
        info = {}
        reusable_select(sql, {"t"}, fingerprint={}, projection=info)
        return info

    wide = key("SELECT count(*) AS n, sum(v) AS total FROM t")
    narrow = key("SELECT sum(v) AS amount FROM t")
    assert wide["scope"] == narrow["scope"]
    assert wide["fields"]["total"] == narrow["fields"]["amount"]
    assert key("SELECT sum(v) AS amount FROM t WHERE v > 1")["scope"] != wide["scope"]
    assert key("SELECT sum(DISTINCT v) AS amount FROM t") != narrow
    for suffix in (" GROUP BY k", " LIMIT 1", " HAVING sum(v)>0"):
        assert not key("SELECT sum(v) AS amount FROM t" + suffix)


def test_complete_header_scan_matches_alias(tmp_path):
    book=openpyxl.Workbook()
    sheet=book.active
    sheet.append(["caption"])
    sheet.merge_cells("A1:B1")
    sheet.append(["group","value"])
    sheet.append(["x",2])
    sheet.append(["x",5])
    raw=io.BytesIO()
    book.save(raw)
    mount(tmp_path,{"input/data/0/header.xlsx":raw.getvalue()})
    row=catalog(workspace=tmp_path)["tables"][0]
    assert row["scan"]==dict(tableName="t1_s1_h2",headerRow=2,rows=2,
                              columns={"1":["text",1],"2":["number",2]})
    assert sql("SELECT count(*) FROM t1_s1_h2",workspace=tmp_path).item()==row["scan"]["rows"]


def test_cached_scan_does_not_rescan(tmp_path, monkeypatch):
    import analysis_sdk.excel as excel
    book = openpyxl.Workbook()
    book.active.append(["day", "value"])
    book.active.append(["Monday", 5])
    buf = io.BytesIO()
    book.save(buf)
    path = "input/data/0/facts.xlsx"
    mount(tmp_path, {path: buf.getvalue()})
    monkeypatch.setenv("SDK_FRAME_CHANNEL", "3")
    cache = {}
    original = excel.workbook
    def expanded(*args, **kwargs):
        return dict(original(*args, **kwargs), metadata="x" * 9000)
    monkeypatch.setattr(excel, "workbook", expanded)

    def memory(key, value=None, *, limit=8192):
        if value is not None and len(value) <= limit:
            cache[key] = value
        assert len(cache.get(key, b"")) <= limit
        return cache.get(key)
    monkeypatch.setattr(tables, "receipt_bytes", memory)
    assert not tables.workbook_index(path, tmp_path, cached_only=True)
    tables.workbook_index(path, tmp_path)
    monkeypatch.setattr(excel, "workbook", lambda *a, **kw: pytest.fail("workbook reopened"))
    index = tables.workbook_index(path, tmp_path, cached_only=True)
    tables.attach_sheets(index, tmp_path, 1)
    assert index["headerSamples"][0]["scan"]["tableName"] == "t1_s1"
