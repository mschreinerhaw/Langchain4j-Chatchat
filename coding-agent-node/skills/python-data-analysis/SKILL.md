---
name: python-data-analysis
description: Analyze authorized datasets, compute and save results per dataset, and produce independent static charts and evidence-based reports.
metadata:
  version: 1.5.0
---

# Python data analysis in Runtime OS

Use this capability when the objective requires dataset exploration, calculations or charts. Choose the methods warranted by the question and evidence. For reusable program design and tests, also consider `python-code-development`.

## Input and evidence

Read the task's input manifest and schema before interpreting storage columns. Runtime OS supplies immutable authorized files; Skills provide methodology only. Use the delivered paths, mappings, presence markers, exact decimal scales and dataset reference IDs. Do not query another database, install packages or infer authorization from examples. Use the execution capability actually advertised by the task: Native Cline tasks run Python through native Shell in their local workspace; managed tasks may advertise `python_execute` for the existing Sandbox. Public supplementary files may be obtained through an authorized `web_download` tool and its verified local path. This Skill itself grants no tool or network authority.

For native JSONL snapshots start with `data-supply-manifest.json` and the source context. Use the SDK below for integrity checks and compact field profiles. The companion `data-acquisition` Skill's helper also supports older images. If the field inventory is incomplete, discover fields in Python. Keep full results and long diagnostic logs in files. See the JSONL example in [data methods](references/data-methods.md).

When analyzing an InnoDB diagnostic, scheduler incident or Java stack trace, use [log-analysis guidance](references/log-analysis.md). Choose parsers and diagnostic sections to fit the available evidence. Keep the complete record available to Python and attach source positions to summaries.

For a delivered Excel original, use the companion `excel-analysis` Skill to verify the workbook and profile the relevant worksheet before computing business metrics.

Inspect row counts, field types, units, date coverage, missing versus null values, duplicate keys and outliers. Preserve identifiers such as customer numbers as strings, including leading zeroes. Report absent fields and incomplete coverage; never invent observations, business definitions, joins, profit, loss or dates.

For Runtime tabular snapshots, the delivered reader descriptor names the installed checksum-verifying transport functions. They return logical dictionaries and leave source selection and analysis to you. Consult [references/data-methods.md](references/data-methods.md) as needed for original formats, multi-source checks and bounded-memory patterns.

## Analysis

The bundled `analysis_sdk` can load, profile and query verified snapshots through `AnalysisContext.from_task()`. OpenCode's `runtime_python_execute` tool runs a workspace script using the preinstalled environment, or accepts `{"module":"analysis_sdk","args":["--profile-all"]}` for the SDK CLI. Use [SDK usage and examples](references/analysis-sdk.md) when those helpers fit the requested analysis.

Use SciPy or scikit-learn when the task calls for statistical tests or models and those packages are already installed in the selected environment. State assumptions, sample size, missing-value treatment and uncertainty. Distinguish descriptive correlation from causation and validate model results with held-out data where applicable.

Define numerator, denominator, units, population and time window before calculating metrics. Use Decimal for exact financial values; retain full precision until presentation. Sort and align periods before time-series, year-over-year or period-over-period comparisons. Distinguish a missing period from zero activity. Guard zero denominators. Check join key cardinality and reconcile row counts and totals after joins; preaggregate where necessary to prevent multiplying amounts.

## Charts and delivery

Use each authorized dataset file as the default unit of analysis. Read and check it, compute the statistics the question needs, and save that result before plotting. Start with one useful PNG per suitable dataset, choosing the chart from its fields and the objective. Use distinct output paths for each dataset. Add a figure when it answers a distinct question. Use a table, statistics or narrative when a plot would add little.

Keep each figure export independent. If an export fails, record the affected dataset and continue with the other datasets and the statistics already saved. Retain successful PNGs and intermediate results within the task's authorized workspace.

Synthesize supported comparisons in the final report using the saved results. Use text for datasets with different populations or incompatible units, and avoid ratios or plots that compare their raw totals. Compute cross-dataset relationships when the objective and verified keys, units and coverage justify it. Explain the evidence limit when a relationship cannot be verified. Continue delivering independent results even when a join or combined chart cannot be completed.

For static PNG reports, use `scripts/static_charts.py` when starting a new figure.
Resolve its path from the staged Skill directory and import it in your existing analysis program.
Call `chart_canvas(title, xlabel=..., ylabel=...)` as a context manager and use
`save_png(fig, report_directory / "charts" / filename)` before leaving it.
Use the preconfigured fonts and verified computed values. Skip empty series before plotting.

Use Matplotlib's `plot`, `bar`, `barh`, `pie` (with wedge width for a donut),
`scatter`, `imshow`, `hist` and `boxplot` for their corresponding data types.
For a combined chart, overlay comparable series with an explicit legend and units.
Use `matplotlib.ticker.FuncFormatter` where values need scaled units or percent labels.

For Markdown + PNG, write the Markdown findings and include verified local PNG references at the relevant passages. For HTML + PNG, use simple static HTML and the same PNG pipeline. With chart automation off, draw only explicitly requested figures. If an optional chart fails, retain the findings and describe the gap. Use Matplotlib with a noninteractive backend for static charts. Choose line charts for trends, bars for category comparisons, histograms/box plots for distributions, and pie charts only for a small, nonnegative part-to-whole distribution. Label titles, axes, units, legends and dates. Use the environment's configured Chinese fonts; do not download fonts at runtime. Close figures after saving and avoid huge images.

For an uneven composition such as InnoDB Buffer Pool usage, prefer horizontal bars for comparing the smaller categories or a 100% stacked bar for showing the whole. If a pie or donut is useful, omit all on-slice text when adjacent labels or percentages collide. Use a legend or adjacent table with each category, count or size, and share calculated from the same denominator. Place the legend or table below the chart when the display slot is narrow. Keep small and zero categories visible in the table. Never merge or drop categories solely to fit labels.

Choose figure dimensions for the report's display slot. Wrap long titles, use horizontal bars for long category labels, and reserve room for legends and axis labels. For Matplotlib, start with `layout="constrained"`; when using `bbox_inches="tight"`, inspect the exported dimensions and margins because it changes the canvas size. Render the saved PNG or SVG and inspect it at the report's actual display width. Fix overlaps and clipping in the plotting code and regenerate the image before reviewing the report page.

Use declared currency/scale and comparable valuation, trade or settlement periods; separate monetary values, percentages, percentage points and basis points. Use a restrained research-report style, signed zero baselines and an explicit market color convention. Distinguish orders from fills, cash flows from returns, and observed activity from inferred long-term preferences. Derive every reconciliation label from actual calculations and retain unresolved evidence limits. Consult [references/financial-reporting.md](references/financial-reporting.md) when the objective needs accounting reconciliation, ambiguous flow ordering or portfolio hypotheses. A price trend or other financial topic alone does not require loading that reference.

Follow the task's existing output row schema, required filenames and visual-report contract. Save charts through the supplied artifact paths and reference only registered artifacts and exact authorized dataset references. A PNG or stdout alone is not the report. Deliver calculated metrics, their basis, data-quality findings, conclusions and explicit limitations. Inspect the actual execution receipt and reviewed report; repair unsupported findings before confirming completion. If required data is unavailable, return the contract's supported limitation/input-required outcome instead of fabricated metrics.
