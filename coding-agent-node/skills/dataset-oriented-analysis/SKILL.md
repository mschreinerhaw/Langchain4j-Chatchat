---
name: dataset-oriented-analysis
description: Analyze authorized file snapshots as independently runnable Python dataset objects and assemble evidence-bound JSON and offline HTML.
---

Use the existing frozen Catalog and its exact workspace-relative paths. Review the user's question, then map each question to candidate datasets in `analysis_plan.json`. Keep dataset selection, statistics and joins in your own code. Use only local authorized inputs.

Use the ready project in `output/source/`. Read `analysis_plan.json` to find the class for the current dataset. Edit only its `validate` and `analyze` methods. The base class loads the verified file and `self.snapshot_evidence()` gives its ID, SHA-256 and evidence reference. Return findings, limitations, dimensions and metrics in `ModuleResult`. Use the existing SDK evidence schema for formally bound metrics. Keep missing values null and distinguish current, cumulative and interval observations.

Run `python output/source/main.py --only <dataset-id>` immediately after editing that class. The command saves its JSON and updates `work/progress.html`. Validate before moving on. Repair a failed module locally and use `--refresh` only after a deliberate logic change. Run without `--only` to assemble saved results without recalculation. Add needed relation dependencies and keys in the plan. The shared renderer writes the HTML. Preserve the framework, result contract and renderer. Extend task-specific findings and use `resultProjection` for additional user-required structured fields. Check formal results with `python -m analysis_sdk.bound_results --check output/result/result.json` and the trusted evidence-binding verifier when available.
