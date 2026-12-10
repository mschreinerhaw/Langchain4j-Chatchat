---
name: report-generation
description: "Render one Markdown or explicitly requested HTML report from calculated results. Reuse Analysis SDK for DataFrame tables, Chinese PNG charts, templates, and file checks."
---

# Report generation

Use this Skill when the task requests a formatted report. Calculate results with your own Python program. Pass findings, summary DataFrames, labels and charts to the preinstalled `analysis_sdk.reporting` library. It renders the template, links local PNG files and checks them. The library does not execute queries or choose conclusions.

- Follow the task's selected format and signed delivery directory. With `MARKDOWN_PNG`, or when no HTML format is requested, produce a single `report.md` and relevant PNG files. With explicit `HTML_PNG` or `HTML_JS`, use that mode to produce a single `report.html`. The SDK's HTML template is offline and static. Add interactivity only when useful and permitted by the selected HTML mode.
- Read [examples/report_example.py](examples/report_example.py) for the short import and invocation. Adapt its call to your existing analysis program. With OpenCode, run the program using `runtime_python_execute` on a workspace-relative Python file. Use the tool allowed by the task and its observed result. No package installation is needed.
- Supply one `Section` per topic with plain narrative, an optional summary pandas DataFrame and optional `Chart` references. Include data coverage, units, source and limitations when relevant. For standalone Markdown tables, call `markdown_table(frame)`; pandas `frame.to_markdown(index=False)` also works.
- Call `save_png(figure, path)` with a Matplotlib figure containing real values. It uses the bundled Chinese font. Add `Chart("charts/name.png", "Description and units")` with a path relative to the report directory.
- `render_report(directory, title, sections, mode=...)` returns the entry and file hashes. A missing, invalid or incorrectly referenced PNG fails before the report entry is written. Log or inspect the receipt without adding it as a deliverable unless requested. Retain required structured results and finish through the normal artifact contract.

For the separate composable JSONL report workflow, where the task explicitly authorizes a frozen Catalog and descriptor, see [Catalog-backed report rendering](references/catalog-report.md). That existing renderer uses a descriptor and supplies evidence-bound metrics for its requested HTML output.
