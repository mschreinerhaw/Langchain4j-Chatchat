---
name: report-generation
description: Create a deterministic static HTML report from structured findings and verified Native Runtime JSONL evidence.
---

# Deterministic report generation

Use this Skill for a standard analysis or data-quality report over Java-delivered Native JSONL. Load `data-acquisition` to understand the snapshot and choose supporting evidence. Use the task's authorized Python environment. Read `schemas/report.json` for the description contract.

1. Write plain-text findings, conclusions and limitations in a JSON description. Give every section its exact supporting `datasetReference` values in `evidence_references`. Review every claim against the actual observations. Report unavailable data as a limitation.
2. Declare metric selectors, with no literal metric values. A selector specifies `name`, `dataset_reference` and `measure`. Use `row_count` for delivered rows, or `null_count` and `missing_count` with an exact `field`. These quantities describe the delivered snapshot only.
   Optionally use `bar_chart` to name two or more directly comparable metrics with the same measure. The bars are embedded in the HTML and use the same computed values as the table.
3. Build the report in a new directory under the task's declared output path. Keep the immutable input manifests unchanged.

```sh
python -B <skill-root>/scripts/build_report.py --workspace . \
  --description output/report-description.json --output output/results/report
```

Read `report.json` and review the generated `report.html`. The engine verifies the active Runtime snapshot and calculates metric values before rendering. It escapes narrative text and emits a self-contained page and file hashes. It does not establish semantic truth. If browser preview is advertised, check desktop and narrow widths before delivery.

Register `report.html` as the one HTML REPORT when the task requests it. Retain JSON and the build receipt if the task permits these companions. Follow `runtime-report-delivery` and the supplied output contract for the required structured result and evidence references. Preserve every required Markdown finding and Java evidence citation. The engine does not submit files or replace Runtime's report or evidence validation.
