---
name: analysis-framework
description: Optional Kedro, DuckDB, Ibis and Quarto starter, with examples and evidence conventions.
metadata:
  version: 1.4.0
---

The dataset catalog describes authorized inputs and their coverage. Local Python and the installed libraries are available. Use the Starter if its Kedro catalog, examples or report template suit the task. Ordinary Python programs and other installed libraries can produce the same signed deliverables.

For a structured result, resolve one candidate through the signed Catalog and run a small calculation through to a checked JSON file before expanding the analysis. Use the exact `datasetReference` with `AnalysisContext.from_task().load_dataset(reference)` from the workspace root. A missing reference is an evidence gap. Use the lookup error to revisit the Catalog and preserve the gap in the result if it remains unresolved.

[Usage and runnable examples](templates/analysis/README.md) cover optional exploration, a business function, and explicit rendering. The submission tool validates and delivers existing files.

Use the authorized catalog to identify source, fields and types before calculating.
Use the catalog's `semantics` declarations and observed types as separate evidence.
An `UNKNOWN` field requires source verification before assigning a business meaning.
Compare observations, interval measurements and cumulative counts using their declared
grain, units and time range. Shared names alone do not establish a join key.

Before writing a calculation, identify the requested kind and the candidate source.
`GAUGE` is a current value, `COUNTER` is cumulative, `INTERVAL` covers a defined
period, `SNAPSHOT` records observations at a point in time, and `HISTOGRAM` is a
distribution. Treat missing declarations as `UNKNOWN`. A cumulative count cannot
answer a current-state question. Use the authorized current snapshot if it covers
the request, distinguish a verified empty result from missing data, and use null
when the necessary evidence is unavailable. A derivation needs an explicit data
definition, complete coverage and compatible time and unit evidence.

`schemaVersion` belongs to the enclosing document. For a requested product or
instance version, find a version observation in the authorized source or trusted
asset declaration and cite it. Version kinds distinguish `INSTANCE_RUNTIME` and
`DATABASE_PRODUCT` from `DATA_STRUCTURE`, `SCHEMA`, `ASSET`, `SNAPSHOT` and
`TEMPLATE`. Leave an unsupported product or instance version unknown.

When the task exposes and authorizes `analysis__analyze_evidence`, you may use it
to check an uncertain statistic, version category or time range. See the
[evidence checker](references/evidence-check.md) for parameters. If this tool is
unavailable or denied, continue with the frozen inputs, their verified Catalog
facts and local computation. State unresolved data limitations in the report.
Use `analysis__search_catalog` when available to find alternatives by keyword, and
use its `nextOffset` to inspect more candidates. Use query `*` to browse datasets
when a keyword or declared-scope search returns no match. A match still needs
source and scope verification. The private explorer also supports `--find QUERY`
for local use when the catalog cannot be disclosed to the model.
Treat `MATCH` as a compatibility check. Exclude `MISMATCH`; for `UNKNOWN`, look
for a better authorized source or explain the evidence gap. Execute and verify
the analysis against the chosen source before delivering it.

When a check contradicts a provisional calculation, edit the source selection
and the calculation together, then rerun the program and regenerate the result.
Changing only the citation cannot correct a calculation. Record an unresolved
metric as null with a reason when no authorized source supports it.

When the delivery contract requires evidence-bound results, use the
[result binding format](references/evidence-bound-results.md).

Optional exploration in the isolated workspace:

```sh
python3 -I -B .agents/skills/*/scripts/explore-data.py --dataset DATASET_REFERENCE --sample 3
```

For a declaration-only check before computing, add `--catalog --field FIELD` and
`--require-statistic-kind GAUGE` or `--require-version-kind DATABASE_PRODUCT`
to an invocation with one dataset and no sample. The private result distinguishes
`MATCH`, `MISMATCH` and `UNKNOWN`. A match covers the kind only. Verify coverage,
observed value, source and units separately.

The profile is saved under `work/data-exploration.json` for local programs. It can
contain protected values. Inspect model-readable catalog fields and approved projection
files through the native reader. Ask for an authorized projection if more observation is
needed. Use `check-delivery.py --report-format markdown-png` for Markdown or
`--report-format html-png` for static HTML. Add `--report-only` when the signed task
has no RESULT. Runtime validates the archived Markdown image references.

Separate the unit, observation time, aggregation interval and cumulative basis.
Confirm the field meaning from authorized evidence. A sample alone does not
establish a total. Run the calculation and independently verify representative
results against the input before preparing the structured result. Preserve nulls
for missing observations and use zero only when it is measured or computed.
Link each material result to its input evidence and generate the report from the
same computed fields. If the model lacks permission to verify an observation,
keep that limitation explicit and request an authorized projection when needed.

Keep code and temporary checks under `work/`. Select finished output files with
the delivery tool and then submit the existing results. The tool writes the
candidate manifest at the workspace root and checks it against the task's
delivery rules.

For a large source file, create a runnable entry point first. Use the native
editor's insertion and unique anchored replacement for subsequent functions.
The pinned editor limits each new-text argument to 6,000 characters. Read the
affected lines after a failed or ambiguous edit, then use the actual file as the
base for the next change. Run the program after changing a calculation.

```sh
python3 -I -B .agents/skills/*/scripts/prepare-delivery.py output/result/result.json output/source/analyze.py
```

For a report, add its path and required local attachments to the command. A
selected directory includes files whose formats are eligible in that directory.
Use explicit paths when a directory contains drafts in an eligible format. Run
the command alone to receive the validation status and artifact count. If the
tool reports a missing artifact, correct the path or generate the missing file.
If the selection is invalid, check the signed directories and file types. Run
the tool again after changing a selected file. Runtime verifies the candidate
independently before publication.

For tasks selecting HTML + JS or explicitly requesting interactive HTML, [offline HTML and interactive charts](references/offline-report.md) use the existing Quarto template and local Plotly with results from any analysis program.

The [database version and evidence guide](references/database-operations.md) describes sampling, missing values and version-specific diagnostics.
