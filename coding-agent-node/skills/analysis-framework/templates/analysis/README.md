# Analysis Starter

The optional Starter provides `work/analysis/analysis.py`. For a Starter report, define `analyze(datasets)` in `work/analysis/business/metrics.py`. The entry can preview an inventory baseline before business code exists. The renderer supports existing task-owned `business/analysis.py` as well.

From the workspace root:

```sh
python -I -B work/analysis/analysis.py check
python -I -B work/analysis/analysis.py analyze
python -I -B work/analysis/analysis.py render
python -I -B work/analysis/analysis.py finish
```

The analysis preview stores computation, chart specifications and evidence references. `render` creates a preview. `finish` writes the Starter's HTML and result JSON. Use any approach that satisfies the task's signed deliverable requirements. `submit_and_exit` validates and publishes existing files. The application controls PDF permissions.

## First calculation

For an exploratory SQL calculation, create `work/analysis/probe.json`. Map a short alias to an exact catalog reference and use a calculation that addresses the task. For example, the synthetic example below summarizes observed latencies by day.

```json
{
  "tables": {"events": "example_events"},
  "sql": "SELECT day, count(latency) AS observed, avg(latency) AS mean_latency FROM events GROUP BY day ORDER BY day",
  "maxRows": 20
}
```

Run `python -I -B -m analysis_sdk --explore` from the workspace root. The SDK verifies the input, runs the query, saves the rows in `work/analysis/exploration/result.json`, and returns compact execution counts to Cline. Use the saved rows in the sandbox to refine the calculation. For a deliverable, keep the final query or expression in the Starter business function so it can run on a new authorized snapshot.

`select_datasets(catalog)` optionally selects exact authorized references. `analyze(datasets)` receives the loaded frames by reference. It can return metrics before the report is ready. Before submitting, provide business findings in `reportMarkdown` or `reports/content.md`. The result may also include `limitations`, `analysisStatus`, and `charts`.

Each metric carries `name`, `value`, `unit`, `scope` (such as current or cumulative), and `source` (a loaded reference). Numeric values are measured, including zero. Use null with `MISSING`, `QUERY_FAILED`, `UNSUPPORTED` or `INSUFFICIENT` as appropriate. The Worker attaches the authorized query interval, snapshot persistence timestamp, and citation when available.

## Runnable synthetic examples

Run the Skill's `examples/prepare_sample.py /path/to/workspace --extended`, then initialize that workspace. Use the entry with `analyze --example <name>`, followed by `render`.

| Example | Expected fixture result |
| --- | --- |
| `analysis` | Ibis counts 2 rows in the first authorized snapshot |
| `relationship` | DuckDB joins accounts and events, matching 3 events across A and B |
| `time_series` | DuckDB aggregates 2 recorded dates, yielding 1 and 2 events |
| `risk` | DuckDB finds 1 observed latency above the example threshold of 30 ms |

Each example returns structured metrics and Plotly chart specifications consumed by Quarto.
