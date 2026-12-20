---
name: report-generation
description: "Compose Markdown and PNG deliverables or standalone offline HTML with Python analysis_sdk.Report, linked ECharts dashboards, filters, tabs, themes, metric cards and tables."
metadata:
  version: 1.7.0
---

# Report generation

Only use results, citations and PNGs verified for the requested targets and period. Report gaps separately for each target. Support qualitative judgments with explicit criteria and evidence. Organize findings, figures, comparisons and limitations in the order that best answers the task. Explain relationships in the narrative using verified results, including when the available evidence cannot establish a relationship. Write Markdown directly or pass findings, summary DataFrames and chart references to the preinstalled `analysis_sdk.reporting` library. Deliver once the report and required results are ready. Extra figures and layout iterations are optional.

- For a linked ECharts dashboard, `r = Report(title, theme="dashboard")`, `r.dashboard(df, x, [charts.line(df,x,y), charts.bar(df,x,z)], filters=[category])`, `r.save("output/report.html")`. Use column names and one ordered DataFrame of displayable columns only. Includes range, category filters, reset, linked hover, click focus and chart/detail tabs. Separate views can use `r.tabs({"Trend": chart, "Rows": df})`.
- For HTML_JS, `from analysis_sdk import Report, charts` provides offline ECharts and responsive components. For example, `Report(title).add(charts.line(df, x, y)).save("output/report.html")` uses column names x and y. Optional signatures and examples are available via runtime_python_execute with module analysis_sdk and args ["--report-help"]. Custom HTML remains supported.
- Follow the task's selected format and signed delivery directory. Choose meaningful filenames for the Markdown report and its PNG files, or for the HTML report when `HTML_PNG` or `HTML_JS` is selected. The SDK's HTML template is offline and static. Add interactivity only when useful and permitted by the selected HTML mode.
- Read [examples/report_example.py](examples/report_example.py) for the short import and invocation. Adapt its call to your existing analysis program. With OpenCode, run the program using `runtime_python_execute` on a workspace-relative Python file. Use the tool allowed by the task and its observed result. No package installation is needed.
- Supply one `Section` per topic with plain narrative, an optional summary pandas DataFrame and optional `Chart` references. Include data coverage, units, source and limitations when relevant. For standalone Markdown tables, call `markdown_table(frame)`; pandas `frame.to_markdown(index=False)` also works.
- Call `save_png(figure, path)` with a Matplotlib figure containing real values. It uses the bundled Chinese font. Add `Chart("charts/name.png", "Description and units")` with a path relative to the report directory.
- Reference successfully exported images with paths relative to the report, such as `![Monthly amount](charts/monthly.png)`. If an export fails, keep the dataset's computed findings, explain the missing figure, and continue building the report from the other results. Deliver text and tables when no images are available. When a required Markdown figure remains unavailable, apply the task's partial-report marker if specified.
- `render_report(directory, title, sections, mode=...)` returns the entry and file hashes. Supply successful chart references. With `allow_unavailable_charts=True`, missing or unreadable PNGs are omitted, their captions are disclosed in the report and their paths appear in the receipt. Keep required structured results and finish through the existing archive and authorized access contract.

For the separate composable JSONL report workflow, where the task explicitly authorizes a frozen Catalog and descriptor, see [Catalog-backed report rendering](references/catalog-report.md). That existing renderer uses a descriptor and supplies evidence-bound metrics for its requested HTML output.
