---
name: analysis-task-planning
description: Plan independent analysis jobs using only an authorized Catalog and a user request.
---
Read the user request and the supplied Catalog metadata. Write `analysis_plan.json` with a `tasks` array. Each item has `task_id`, `objective`, `source_dataset_ids`, `expected_metrics`, `dimensions` and `depends_on`. Use exact dataset IDs; dependencies are task IDs and must be acyclic. Make the objectives testable and preserve user questions that cannot yet be answered. Use no raw data or business MCP. Finish after writing the plan.
