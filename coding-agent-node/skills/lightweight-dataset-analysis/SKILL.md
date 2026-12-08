---
name: lightweight-dataset-analysis
description: Compute from authorized snapshots with the ready Python project and deliver measured JSON plus offline Matplotlib PNG.
---

Use the ready project in `output/source/`. Start with the dataset needed to answer the main question. Its ID, module and exact file path come from the supplied plan and Catalog. Edit the module's calculation and run `python output/source/main.py --only "<dataset-id>"` as soon as it is ready. Check the saved JSON. Fix only the failed module. Keep successful checkpoints and refresh only when you deliberately change the calculation.

The base class loads the hash-verified file. Use `self.snapshot_evidence()` for provenance. Distinguish current, cumulative and interval observations. Preserve null and explain unavailable evidence. Keep calculation and brief findings together in each module result. Use the pre-existing public result contract and the plan's `resultProjection` hook to provide the final user-required fields. `python output/source/main.py` aggregates saved modules, serializes the final JSON first and generates PNG charts directly from measured metrics grouped by scope and unit. Check the files and the accompanying chart data. Keep calculations if plotting fails, then fix only the chart issue.

Return Python, formal JSON, PNG, concise findings and evidence. HTML, CSS, JavaScript and PDF are outside this task.
