---
name: analysis-framework
description: Optional Kedro, DuckDB, Ibis and Quarto starter, with examples and evidence conventions.
metadata:
  version: 1.4.0
---

The dataset catalog describes authorized inputs and their coverage. Local Python and the installed libraries are available. Use the Starter if its Kedro catalog, examples or report template suit the task. Ordinary Python programs and other installed libraries can produce the same signed deliverables.

For repeated analyses, check `analysisPrograms` in the frozen Catalog and look
for an existing workspace program. Compare its inputs, parameters, output schema
and metric definitions with the request. Run a compatible authorized program on
the current snapshot and independently check the results. Adapt a workspace copy
if the execution reveals a gap. Use only the Starter components needed for the
task.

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

When a question admits competing sources, compare candidates before writing the
analysis. The optional [evidence checker](references/evidence-check.md) can
clarify the selected snapshot, declared statistic, version category, time coverage and unit.
Treat `MATCH` as a compatibility check. Exclude `MISMATCH`; for `UNKNOWN`, look
for a better authorized source or explain the evidence gap. Execute and verify
the analysis against the chosen source before delivering it.

When a check contradicts a provisional calculation, edit the source selection
and the calculation together, then rerun the program and regenerate the result.
Changing only the citation cannot correct a calculation. Record an unresolved
metric as null with a reason when no authorized source supports it.

Use the [result binding format](references/evidence-bound-results.md) when
the user requests a structured provenance artifact.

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

Keep temporary checks under `work/` and save requested files in the
delivery directories. Finish through Cline's native completion. Use the
selection helper if a directory contains drafts that should stay out of delivery.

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
Use explicit paths when a directory contains drafts in an eligible format.
The selection helper checks paths, formats and the requested structure, then
writes the inventory.

For tasks selecting HTML + JS or explicitly requesting interactive HTML, [offline HTML and interactive charts](references/offline-report.md) use the existing Quarto template and local Plotly with results from any analysis program.

The [database version and evidence guide](references/database-operations.md) describes sampling, missing values and version-specific diagnostics.
