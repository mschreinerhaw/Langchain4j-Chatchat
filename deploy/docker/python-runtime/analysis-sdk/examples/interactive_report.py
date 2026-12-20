"""Interactive fixtures with authorized display columns only."""
from analysis_sdk import Report, charts
import pandas as pd


def build():
    df = pd.DataFrame({"月份": [f"{i} 月" for i in range(1, 7)],
                       "季度": ["一季度"] * 3 + ["二季度"] * 3,
                       "数量": [30, 45, 36, 54, 63, 60]})
    df["环比（%）"] = (df["数量"].pct_change() * 100).round(2)
    page = Report("上半年资讯趋势", theme="dashboard", subtitle="模拟数据 · 环比按原始月份计算，筛选仅改变显示范围")
    page.metrics([{"label": "半年总量", "value": df["数量"].sum(), "unit": "条"},
                  {"label": "半年月均", "value": df["数量"].mean(), "unit": "条"}])
    page.dashboard(df.fillna("—"), "月份", [
        charts.line(df, "月份", "数量", "每月资讯量（条）"),
        charts.bar(df, "月份", "环比（%）", "较上月变化（%）"),
    ], filters=["季度"])
    page.notice("悬停可对照同月数据，点击数据点聚焦该月，再次点击或重置即可恢复。")
    return page


if __name__ == "__main__":
    build().save("output/dashboard.html")
