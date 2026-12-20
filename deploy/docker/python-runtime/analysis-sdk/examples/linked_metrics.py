"""固定统计与可筛选指标并存的独立示例，使用模拟数据。"""
from analysis_sdk import Report, charts
import pandas as pd


def build():
    frame = pd.DataFrame({"月份": [f"{month}月" for month in range(1, 7)],
                          "季度": ["一季度"] * 3 + ["二季度"] * 3,
                          "数量": [30, 45, 36, 54, 63, 60]})
    frame["环比（%）"] = (frame["数量"].pct_change() * 100).round(2)
    report = Report("月度资讯数量与环比", subtitle="模拟数据 · 1 至 6 月")
    report.metrics([dict(label="全期总量", value=int(frame["数量"].sum()), unit="条")])
    report.dashboard(
        frame.fillna("—"), "月份",
        [charts.combo(frame, "月份", "数量", "环比（%）", "数量（左轴）与环比（右轴，%）")],
        columns=1, filters=["季度"],
        live_metrics=[dict(label="选中合计", field="数量", op="sum", unit="条"),
                      dict(label="选中月均", field="数量", op="mean", unit="条")])
    report.notice("选择季度、月份区间或点击数据点后，合计和月均随可见月份更新。环比始终以原始上月为基准。")
    return report


if __name__ == "__main__":
    build().save("output/linked-metrics.html")
