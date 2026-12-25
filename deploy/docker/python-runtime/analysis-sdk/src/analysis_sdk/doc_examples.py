"""Trusted, deterministic examples. Run only while building the image."""


def sdk_query():
    import analysis_sdk as sdk
    import polars as pl
    import struct
    # Example fixed-width binary records. Use the actual source format.
    raw = bytes.fromhex("010002 020007 010003")
    records = list(struct.iter_unpack(">BH", raw))
    frame = pl.DataFrame(records, schema={"k": pl.UInt8, "v": pl.UInt16}, orient="row")
    assert frame.height * 3 == len(raw)
    result = sdk.query("SELECT k, sum(v) AS total FROM stage GROUP BY k ORDER BY k",
                       tables={"stage": frame})
    assert result.to_pylist() == [{"k": 1, "total": 5}, {"k": 2, "total": 7}]
    report = sdk.Report("Totals")
    report.table(result.to_pandas())
    report.save("output/totals.html")


def sdk_read():
    import analysis_sdk as sdk
    df = sdk.read_file("sample.csv")
    assert df.height == 2
    assert sdk.first_row(df)


def report_metrics():
    from analysis_sdk import Report, charts
    import polars as pl
    frame = pl.DataFrame({"group": ["A", "B"], "qty": [2, 3]})
    report = Report("Volume")
    report.metrics([dict(label="Total", value=frame["qty"].sum(), unit="items")])
    report.add(charts.bar(frame, "group", "qty")).table(frame)
    assert "Total" in report.render()
    report.save("output/volume.html")


def sdk_report():
    from analysis_sdk import Report
    from pathlib import Path
    report = Report("Example")
    report.summary("Sample result")
    report.save("output/report.html")
    assert Path("output/report.html").stat().st_size > 0


def polars_join():
    import polars as pl
    left = pl.DataFrame({"k": [1, 2]})
    right = pl.DataFrame({"k": [1, 1], "v": [2, 3]})
    grouped = right.group_by("k").agg(pl.col("v").sum().alias("total"))
    result = left.join(grouped, on="k", how="left", validate="1:1")
    assert result.sort("k")["total"].to_list() == [5, None]


def polars_condition():
    import polars as pl
    df = pl.DataFrame({"v": [1, 0]})
    flag = pl.when(pl.col("v") > 0).then(pl.lit("yes")).otherwise(pl.lit("no"))
    assert df.lazy().select(flag.alias("flag")).collect()["flag"].to_list() == ["yes", "no"]


def duckdb_window():
    import analysis_sdk as sdk
    import polars as pl
    df = pl.DataFrame({"k": [1, 1, 2], "v": [2, 3, 4]})
    sql = "SELECT k, v FROM a QUALIFY row_number() OVER (PARTITION BY k ORDER BY v DESC)=1 ORDER BY k"
    assert sdk.query(sql, tables={"a": df})["v"].to_pylist() == [3, 4]


def arrow_schema():
    import pyarrow as pa
    data = pa.table({"v": ["1", "2"]})
    result = data.cast(pa.schema([("v", pa.int64())]))
    assert result["v"].to_pylist() == [1, 2]


def excel_roundtrip():
    import openpyxl
    import xlsxwriter
    from io import BytesIO
    stream = BytesIO()
    with xlsxwriter.Workbook(stream, {"in_memory": True}) as book:
        book.add_worksheet("sample").write_row(0, 0, ["k", "v"])
    stream.seek(0)
    sheet = openpyxl.load_workbook(stream).active
    assert list(sheet.values) == [("k", "v")]


def plot():
    from matplotlib.figure import Figure
    from io import BytesIO
    fig = Figure()
    fig.subplots().bar(["a", "b"], [1, 2])
    output = BytesIO()
    fig.savefig(output, format="png")
    assert output.getvalue().startswith(b"\x89PNG")


def multi_report():
    from analysis_sdk.frontend_report import generate
    chart = dict(chartType="donut", data=dict(categories=["A", "B"], series=[dict(name="v", data=[2, 3])]))
    report = generate(dict(title="Overview", sections=[dict(title="Share", charts=[chart])]))
    assert report["charts"] == 1


CASES = [
    ("analysis-sdk", "Report.metrics", "KPI card items label value unit Report.table charts.bar 指标卡", report_metrics),
    ("analysis-sdk", "frontend_generate_report", "多图报告 环形图 图表 donut pie sections charts inline", multi_report),
    ("analysis-sdk", "query", "SQL 分组 聚合 结构化 临时表 DuckDB 报告", sdk_query),
    ("analysis-sdk", "read_file", "读取 挂载 sample.csv 两行 预览 first_row", sdk_read),
    ("analysis-sdk", "Report.save", "成果输出 报告 HTML", sdk_report),
    ("polars", "DataFrame.join", "关联 分组 聚合 group_by", polars_join),
    ("polars", "when", "LazyFrame 条件 ColumnNotFoundError pl.lit", polars_condition),
    ("duckdb", "window", "窗口函数 QUALIFY 排序 分组", duckdb_window),
    ("pyarrow", "Table.cast", "Schema 类型转换", arrow_schema),
    ("openpyxl", "load_workbook", "Excel 读取", excel_roundtrip),
    ("xlsxwriter", "Workbook", "Excel 写入", excel_roundtrip),
    ("matplotlib", "Figure.savefig", "绘图 图表 柱状图 PNG", plot),
]
