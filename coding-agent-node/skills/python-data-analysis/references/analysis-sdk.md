# Analysis SDK

## Choose an existing operation when it covers the question

Use only advertised capabilities and current verified receipts. A profile can answer a schema or missing-value question directly. For joins, grouping and windows, runtime_python_analysis_query accepts one DuckDB SELECT with alias-to-tableRef or dataset ID mappings. runtime_python_analysis_explore keeps scratch results out of delivery. Use the real grain and keys, check multiplicity, and distinguish a preview from the complete result. Reuse dashboardInputs or resultRef when the computation already exists.

Query catalog tables directly when possible. If a source requires a custom decoder, use it only to build a typed frame. Check the decoded rows against the source, then resume DuckDB SQL. With a validated Polars or Arrow frame named decoded containing category and amount, an authorized HTML summary can stay in one script.

```python
from analysis_sdk import query, Report
result = query("SELECT category, sum(amount) AS total FROM stage GROUP BY category ORDER BY category",
               tables={"stage": decoded})
page = Report("Totals by category")
page.table(result.to_pandas())
page.save("output/report.html")
```

Each binding is local to that query. For a tool-issued resultTable use frontend_generate_report directly.

## Optional HTML_JS components

```python
from analysis_sdk import Report, charts
page = Report(title, theme="professional", subtitle=scope)
page.summary(findings).metrics([{"label": label, "value": total, "unit": unit}])
page.columns(charts.line(df, x, y), charts.bar(df, x, y))
page.section(section_title).table(df).markdown(conclusions)
page.save("output/report.html")
```

Supply your own authorized DataFrame and column names. No network, external JS or companion files are required. Markdown inside this component is text and tables, without external links, images or raw HTML. Keep the rendered file within 2 MiB. Use the advertised offline browser check. Standalone PNG, spreadsheet and Markdown deliverables remain separate. Use custom code for other layouts. Run `python -m analysis_sdk --report-help` for chart types and themes.

Use `page.dashboard(df, x, [charts.line(df,x,y), charts.bar(df,x,z)], filters=[category], columns=2)` for linked charts with matching rows, range and category filters, reset and detail tabs. The full DataFrame ships in the HTML, including initially hidden rows. Select only authorized display columns first. Independent views: `page.tabs({"A": chart, "B": df})`.

## Snapshot access

Use the exact dataset references shown in the task inventory. The SDK verifies the transport-bound manifest and checks the size, SHA-256 and row count of each selected snapshot. For a missing source, inspect the supply facts and continue with other authorized sources where possible. Handle incomplete input explicitly. Use `allow_partial=True` only when the requested calculation can use partial data and the report explains its coverage. Preserve IDs as strings and specify Decimal scale for money.

Run `python -m analysis_sdk` to list the task catalog and environment versions. Add `--dataset` with an exact reference to obtain a column profile and evidence receipt.

For multiple datasets use `python -m analysis_sdk --profile-all` once per input snapshot. It reports row counts, field types, null counts, evidence and per-dataset error codes without printing data rows. Reuse that response while the input snapshot version is unchanged. Use `--dataset` when the objective needs only one source.

Use `python -I -m analysis_sdk --discover` to read the task's authorized program discovery receipt. If the direct SQL tool is unavailable and only registered dataset IDs are needed, write a small request under `work/` and run `python -I -m analysis_sdk --query-request work/query.json`.

```json
{"sql":"SELECT count(*) AS total FROM accounts", "tables":{"accounts":"customer_accounts"}, "resultPath":"output/result/account-count.json", "maxRows":100}
```

Replace the dataset reference with the one delivered for this task. Set `reportPath` to write a Markdown or HTML table from the same rows. Receipts include the source snapshot, output references and content hashes. The query runs one SELECT against registered snapshot tables. The delivery contract still determines the required result schema and report contents.

```python
from analysis_sdk import AnalysisContext
import polars as pl

ctx = AnalysisContext.from_task()
for dataset in ctx.list_datasets():
    print(dataset.id, dataset.status, dataset.row_count, dataset.fields)

# Replace the reference and column names with those delivered for this task.
accounts = ctx.load_dataset(
    "customer_accounts",
    required_fields=("branch_name", "debt"),
    schema_overrides={"debt": pl.Decimal(24, 4)},
)
summary = ctx.query(
    """SELECT branch_name, count(*) AS accounts, sum(debt) AS total_debt
       FROM accounts GROUP BY branch_name
       ORDER BY total_debt DESC NULLS LAST, branch_name""",
    tables={"accounts": accounts},
)
print(ctx.evidence("customer_accounts"))
```

DuckDB returns Arrow. Use `pl.from_arrow(summary)` for Polars operations or `summary.to_pylist()` for the computed rows. Use explicit SQL ordering when output order matters and bind user values via `parameters`. Constrain preview output before printing. A DuckDB bind error is a reason to inspect the actual schema and update the failed query.

Use `ctx.write_result(data, path="output/result/result.json")` only when the delivery contract requires that file, with the supplied result schema. Decimal values are serialized as exact JSON strings by default. In a numeric contract, use the agreed representation and review precision. If the task selects HTML output, to render a standalone HTML table, pass the same computed rows to `ctx.write_report(title, rows, path="output/report/report.html")`. For Native report composition and charts, follow the selected report Skill and the task's delivery rules. Keep evidence references verbatim.

When an earlier version was explicitly supplied in the task, adapt its parameters and only change the relevant module for new dimensions. Use approved Studio code-reuse inputs with pinned versions and hashes when that capability is enabled. Preserve the source version and execution receipts when proposing a candidate for review.
