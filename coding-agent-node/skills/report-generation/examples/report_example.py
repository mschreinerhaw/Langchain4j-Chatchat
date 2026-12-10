"""Illustrative synthetic inputs. Use the task's calculated values in a real report."""
from pathlib import Path

import pandas as pd
from matplotlib import pyplot as plt

from analysis_sdk.reporting import Chart, Section, render_report, save_png

directory = Path("output/report")
summary = pd.DataFrame({"月份": ["一月", "二月"], "合计": [7, 16]})
figure, axis = plt.subplots(layout="constrained")
axis.bar(summary["月份"], summary["合计"])
axis.set(title="示例数据趋势", ylabel="合计")
chart = Chart("charts/monthly.png", "合计随月份变化")
save_png(figure, directory / chart.path)
plt.close(figure)

receipt = render_report(directory, "示例分析", [
    Section("月度合计", "数据为两行合成样例。", summary, (chart,)),
])
print(receipt)
