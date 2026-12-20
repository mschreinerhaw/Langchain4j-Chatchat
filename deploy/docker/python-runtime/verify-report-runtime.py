"""Exercise reporting using the same isolated interpreter flags as the Worker."""
from importlib import import_module
from pathlib import Path
from tempfile import TemporaryDirectory

import pandas as pd
from matplotlib import pyplot as plt

from analysis_sdk import Report, charts
from analysis_sdk.reporting import Chart, Section, render_report, save_png


for module in ("pandas", "numpy", "polars", "pyarrow", "duckdb", "scipy", "matplotlib", "seaborn",
               "tabulate", "markdown", "jinja2", "openpyxl", "xlsxwriter", "PIL"):
    import_module(module)

frame = pd.DataFrame({"标题": ["一月", "<二月>|001"], "金额": [7, 16]})
assert [cell.strip() for cell in frame.to_markdown(index=False).splitlines()[0].strip("|").split("|")] == list(frame.columns)
with TemporaryDirectory() as temp:
    root = Path(temp)
    # Run in both the standalone OCI Shell and Native Worker images.
    interactive = Report("Offline SDK check")
    interactive.columns(charts.bar(frame, "标题", "金额"))
    html = interactive.render()
    assert charts.echarts_script() in html and 'id="options"' in html
    assert "<script src=" not in html
    chart = Chart("charts/monthly.png", "月度金额")
    figure, axis = plt.subplots(layout="constrained")
    axis.bar(frame["标题"], frame["金额"])
    axis.set(title="中文图表", ylabel="金额")
    for mode in ("MARKDOWN_PNG", "HTML_PNG"):
        directory = root / mode
        save_png(figure, directory / chart.path)
        sections = [Section("月度汇总", "合成数据。", frame, (chart,))]
        receipt = render_report(directory, "自检报告", sections, mode=mode)
        assert len(receipt["files"]) == 2
        body = (directory / receipt["entry"]).read_text(encoding="utf-8")
        assert chart.path in body and "月度汇总" in body
        assert sum(path.suffix in (".md", ".html") for path in directory.glob("*")) == 1
        if mode == "MARKDOWN_PNG":
            assert r"&lt;二月&gt;\|001" in body and "](charts/monthly.png)" in body
        else:
            assert "&lt;二月&gt;|001" in body and 'src="charts/monthly.png"' in body
        (directory / chart.path).write_bytes(b"this is not a PNG")
        try:
            render_report(directory, "自检报告", sections, mode=mode)
        except OSError:
            assert (directory / receipt["entry"]).read_text(encoding="utf-8") == body
        else:
            raise AssertionError("Report renderer accepted a corrupt PNG")
        limited = render_report(directory, "自检报告", sections, mode=mode, allow_unavailable_charts=True)
        assert limited["unavailableCharts"] == [chart.path] and len(limited["files"]) == 1
        degraded_body = (directory / limited["entry"]).read_text(encoding="utf-8")
        assert "图表未生成" in degraded_body and "月度汇总" in degraded_body
        assert chart.path not in degraded_body
    plt.close(figure)

print("Reporting runtime: dependency imports, pandas Markdown, both explicit templates and Chinese PNG verified.")
