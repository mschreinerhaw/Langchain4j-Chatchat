"""Offline fixture factory. Run outside the task workspace."""
import csv
import json
from pathlib import Path

import openpyxl
import polars as pl

book = openpyxl.Workbook()
for n, title in enumerate(["East", "West"]):
    sheet = book.active if not n else book.create_sheet()
    sheet.title = title
    sheet.append(["Synthetic", None, None, None])
    sheet.merge_cells("A1:D1")
    sheet.append(["code", "day", "units", "cents"])
    for i in range(1, 41):
        sheet.append([f"{i:03}", f"2026-01-{i % 28 + 1:02}", i+n, None if i%11 == 0 else 10*i+n])
book.save("sample.xlsx")
pl.DataFrame({f"v{k}": [(i*3+k)%101 for i in range(12000)] for k in range(60)}).write_parquet("wide.parquet")
for filename, table in [("items.csv", [["id", "segment"], ["A","X"], ["A","X"], ["B","Y"]]),
                        ("facts.csv", [["id", "units"], ["A",3], ["B",7], ["A",9], ["C",4]])]:
    with open(filename, "w", newline="") as f:
        csv.writer(f).writerows(table)
cases = {
    "excel": (["sample.xlsx"], "仅离线分析附件。按工作表汇总数据行数、units 合计、cents 缺失数及非空合计，按表名排序。生成含各表数值对比图和汇总表的离线 HTML 报告，另交付 result.json，内容为按顺序排列的二维数组，每行依次为表名及上述四个整数。",
              "沿用同一工作簿，这次只统计 code 001 至 010（含）且 cents 非空的记录，重新按同样顺序和格式交付 HTML 和 result.json。"),
    "wide": (["wide.parquet"], "仅离线分析附件，筛选 v0 小于 20 的行，按 v1 升序分组统计行数和 v59 之和。交付含图表和明细表的离线 HTML 报告和 result.json，JSON 为按顺序排列的二维数组，每行依次为 v1、行数、合计三个整数。"),
    "join": (["items.csv","facts.csv"], "仅离线分析附件。items 去除完全重复行后按 id 左关联到 facts，保留所有事实，未匹配标为 Z。按 segment 升序汇总事实行数和 units 合计，交付含图表和汇总表的离线 HTML 报告和 result.json，JSON 为二维数组，每行依次为 segment、行数、合计。")
}
Path("cases.json").write_text(json.dumps(cases,ensure_ascii=False))
