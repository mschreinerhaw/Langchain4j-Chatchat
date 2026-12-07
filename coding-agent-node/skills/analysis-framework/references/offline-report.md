# Offline HTML and interactive charts

You can render a prepared report document without starting the analysis framework. The file below is a small example of the input format.

```json
{
  "title": "Sample review",
  "markdown": "## Findings\n\n| Region | Count |\n|---|---:|\n| North | 4 |",
  "metrics": [{"label": "Regions", "value": 1}],
  "charts": [{"data": [{"type": "bar", "x": ["North"], "y": [4]}], "layout": {"title": {"text": "Counts"}}}]
}
```

```sh
python3 -I -B .agents/skills/*/scripts/render-report.py work/report-input.json output/report/report.html
python3 -I -B .agents/skills/*/scripts/check-delivery.py
```

Run the checker as a separate command to receive its diagnostic codes. The glob selects the installed Skill when only one copy is present. The renderer also accepts a `.pdf` destination when the task authorizes one. Write the required result JSON separately in the declared result folder. Keep intermediate JSON and drafts under `work/`. The checker reports directory, schema, script syntax and offline dependency issues. A local check does not run a browser; use the authorized preview for the final HTML if available. The checker accepts its current-file evidence with `--browser-receipt`.

The bundled `templates/analysis/reports/report.qmd` renders Markdown findings, tables, source references and local Plotly figures into one responsive HTML file. This path is relative to the installed Skill directory. For a workspace with one copy of the template:

```sh
mkdir -p work/report
cp .agents/skills/*/templates/analysis/reports/report.qmd work/report/report.qmd
```

The template can render results from ordinary Python or any installed analysis framework. It reads prepared content files, so rerendering does not rerun the analysis.

Set the report title in the copied template. Put the narrative, Markdown tables, evidence references and limitations in `_findings.md`. Create `_static.md` alongside it, even for an HTML-only render. It may be empty for HTML. Keep any required structured result in the task's separate result directory.

For HTML charts, put the output of the following Python example in `_interactive.md` alongside the template. Replace the example with figures made from your computed values. For multiple figures, embed Plotly in the first fragment and pass `include_plotlyjs=False` for the rest.

```python
from pathlib import Path

import plotly.express as px

figure = px.bar(x=["North", "South"], y=[4, 7], labels={"x": "Region", "y": "Count"})
fragment = figure.to_html(full_html=False, include_plotlyjs=True, config={"responsive": True})
Path("_interactive.md").write_text("```{=html}\n" + fragment + "\n```\n", encoding="utf-8")
```

Render from the directory containing the template and content files:

```sh
quarto render report.qmd --to html
```

Check the exit status and verify that `report.html` opens offline with visible findings, readable tables and working interactive charts before copying it to the requested report directory. If Quarto reports a missing include, check the filenames next to `report.qmd`. Leave out external fonts and chart CDNs. The template also supports optional Typst PDF rendering with `_static.md` for print-safe chart images or tables. Use the application’s authorized PDF export when delivery specifies it.

## Reuse values from the structured result

Generate numeric and status displays from the same result object used to write the
result JSON. For HTML text, mark a display to have the delivery checker compare
it with the delivered result. The pointer uses JSON Pointer syntax.

```html
<p>Findings <data data-result-pointer="/metrics/finding_count/value">0</data></p>
<p>Median response <data data-result-pointer="/metrics/median/value">&mdash;</data> ms</p>
```

Put units and explanatory text outside the element. Use plain numbers without
group separators, JSON spelling for booleans, and an em dash when the JSON value
is null. A metric object with `status: "missing"` must also have a null value.
Keep the reason for missing data, units, source, scope, period and
evidence in the structured result. The check covers marked values and missing
references. Generate chart series from the same result object and verify the
charts separately. The checker does not infer claims from unmarked prose or
evaluate how a business value was calculated.
For result scope, use the source's measurement basis. A reading at a single
sampling time is current. An aggregation across a selected observation window is
period-scoped. A source counter measured since reset is cumulative. Keep the
window or reset reference with the result when the source supplies it.
