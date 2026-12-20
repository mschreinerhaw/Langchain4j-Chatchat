"""Generate an offline example using six synthetic monthly observations."""
from pathlib import Path

import pandas as pd

from analysis_sdk import Report, charts


def build():
    frame = pd.DataFrame({"月份": [f"{i} 月" for i in range(1, 7)],
                          "数量": [30, 45, 36, 54, 63, 60]})
    values = frame["数量"]
    changes = values.pct_change()
    frame["环比（%）"] = (changes * 100).round(2)
    report = Report("上半年资讯量回顾", subtitle="1–6 月  /  模拟数据  /  统计单位为条")
    report.metrics([
        {"label": "累计数量", "value": values.sum()},
        {"label": "月均数量", "value": values.mean()},
        {"label": "月度峰值", "value": values.max()},
        {"label": "末月环比", "value": changes.iloc[-1], "format": "percent"},
    ])
    report.summary("5 月达到峰值，6 月小幅回落。6 月的数量仍为 1 月的两倍。")
    report.columns(charts.line(frame, "月份", "数量", "每月资讯量（条）"),
                   charts.bar(frame, "月份", "环比（%）", "较上月变化（%）"))
    report.section("月度明细").table(frame.fillna("—"))
    report.notice("首月缺少上月数据，不计算环比。百分比按未取整的月度数量计算。")
    return report


if __name__ == "__main__":
    build().save(Path("output/report.html"))
