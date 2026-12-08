---
name: dataset-analysis-worker
description: Execute one authorized dataset task using the ready Python analysis project.
---
Use the supplied job objective and authorized Catalog. Look up the ready module in `output/source/analysis_plan.json`. Use the base loader and snapshot provenance rather than rebuilding them. Edit the corresponding business class, execute `python output/source/main.py --only "<dataset-id>"`, and inspect the saved result. Follow the job's requested JSON fields. Leave unavailable observations explicit. Use no business MCP and no frontend files. Preserve your source and calculation results.

When the project includes `core/data_loader.py` with `load_with_provenance`, inspect its reported physical field types and trusted conversion declarations. Keep undeclared types as supplied. When the task requests the fixed single-dataset result envelope, set scopes and units in the returned `ModuleResult.metrics`, then run `python output/source/main.py --submit` after the module succeeds. Check the exit status and resulting JSON receipt before finishing.
