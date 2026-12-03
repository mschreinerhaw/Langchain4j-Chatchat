---
name: report-generation
description: Compose professional reports from verified Native Runtime JSONL using the repository report renderer.
---

# Deterministic report generation

## Composable report descriptor

Use `schemas/report-descriptor.json` when the task advertises both `report-generation` and `report-designer`. Component order follows the description. Choose `corporate-blue`, `financial-research`, `executive`, `minimal`, or `dark`, and a `stacked`, `cards`, or `columns` layout. In a component, `data_ref` is the exact Catalog `datasetReference`. Use `row_count`, `null_count` or `missing_count` to request an aggregate. A field count requires an exact `field`. The binder supplies numeric values and distinguishes verified empty, missing and unknown evidence.

```json
{
  "schemaVersion": "runtime-report-descriptor.v1",
  "report_type": "standard_analysis",
  "title": "Snapshot review",
  "theme": "corporate-blue",
  "layout": "cards",
  "sections": [
    {
      "title": "Current observations",
      "components": [
        {
          "type": "metric_card",
          "label": "Delivered observations",
          "data_ref": "dataset-reference",
          "measure": "row_count"
        },
        {
          "type": "conclusion",
          "content": "The snapshot covers a single sampling window.",
          "evidence_references": ["dataset-reference"]
        }
      ]
    }
  ],
  "limitations": ["The snapshot provides no time series."]
}
```

For comparable, verified aggregates, add a `chart` component with `title`, `kind`, ordered `categories`, and named `series`. Each series has `label` and one metric selector in `points` for each category, in the same order. Supported kinds are `line`, `bar`, `stacked_bar`, `donut`, and `heatmap`. Use a line for ordered observations with two or more valid points and one series for a donut. Use a common `link_group` only with identical categories in the same order. The builder packages catalog-verified ECharts assets and retains an exact-value table with evidence links. Keep the generated `assets/` beside `report.html`. Choose metric cards or tables when evidence is insufficient or optional charts are disabled.

For a lock-wait topology, use `type: "lock_wait_graph"`, `title`, and `data_ref` only when the frozen Catalog has authorized `reportProjection: "mysql-lock-waits.v1"` for that reference. The builder checks the source hash, derives the edges and transaction aliases, and includes linked details for reading and printing. Keep raw SQL and transaction identifiers in the protected workspace. Explain coverage when the Catalog cannot support a relationship.

Use the command below for either descriptor format. The trusted host can add `--pdf` when its existing print service is configured with `HUB_URL` and `HUB_TOKEN`. The printer receives only the rendered HTML. Both files share the same evidence and the receipt records their SHA-256 digests. Task callers use the existing authorized PDF export path.

## Existing static description

Use this Skill for a static analysis or data-quality report over Java-delivered Native JSONL. Start with the verified facts and source references in the Catalog. Use `data-acquisition` when coverage or source identity needs checking. Read `schemas/report.json` for the narrative input to the existing renderer.

1. Write `work/report-description.json` with `report_type`, `title`, `sections` and any `limitations`. Use plain text for section content and give each section its exact supporting `datasetReference` values in `evidence_references`. Distinguish observations, hypotheses, unavailable data and the limits of the sampling window.
2. Add metric selectors only when they serve the report. A selector supplies `name`, `dataset_reference` and `measure`. Use `row_count` for delivered rows, or `null_count` and `missing_count` with an exact `field`. For a facts projection, its delivered row count describes the projection. Use the original source receipt for the original row count and verified empty status.
   Optionally use `bar_chart` to name two or more directly comparable metrics with the same measure. The bars are embedded in the HTML and use the same computed values as the table.
3. Run the supplied renderer in the task's authorized local Python environment. Use the actual Skill directory from the task's discovery index. The renderer creates `--output` itself. Leave that directory absent until the command runs.

```sh
python -B <skill-root>/scripts/build_report.py --workspace . \
  --description work/report-description.json --output output/report-build
```

The description can be as small as this example. Replace `dataset-reference` with the exact value in the Catalog.

```json
{
  "report_type": "standard_analysis",
  "title": "Snapshot review",
  "sections": [
    {
      "title": "Findings",
      "content": "The snapshot covers a single sampling window.",
      "evidence_references": ["dataset-reference"]
    }
  ],
  "limitations": ["The snapshot provides no time series."]
}
```

The renderer verifies the immutable snapshot, computes selected metrics and returns a build receipt with the generated file hashes. Review the narrative and source references in the description. Use the receipt for file integrity and use any available authorized preview for presentation. The approved report can contain findings, aggregates, source identifiers and evidence references. Keep raw snapshot contents, intermediate rows and detailed diagnostics in the task's protected workspace.

Resolve the HTML entry from `build_receipt.json` (`entry`, relative to `--output`). The renderer writes `report.html`. Verify that file is nonempty before opening it or validating its links. If generation or this check fails, stop the validation step and fix generation first. When rebuilding, use a fresh staging directory and retain the previous delivery until the replacement has passed its checks.

When the task uses the node artifact protocol, call `submit_and_exit` to run the trusted Python check on the final report, result JSON, and referenced local attachments. Repair only the cited files and submit again. Keep source snapshots and already completed analysis intact.

Place the generated `report.html` and its generated `assets/`, if present, in the task's declared report directory and finish through native completion. Retain `report.json` and `build_receipt.json` as internal build evidence. Include a companion or a selection manifest only when the task contract requests it. Runtime performs evidence validation and formal archiving.
