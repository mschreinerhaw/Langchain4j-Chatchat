---
name: catalog-selection
description: Select published templates or capabilities from the authorized catalog.
---

Read `catalog-manifest.json` and the relevant template pages. Use the original question and any interpretation, workflow, selected assets or collected evidence supplied by Runtime. Match the requested target, environment and data needs. In runtime-capabilities mode, select the smallest set that covers gaps in the configured workflow and include the executor when needed. Select DOCUMENT_SEARCH for requests that can be served by document evidence. Honor publisher-designated REQUIRED templates and avoid repeating successful template and asset pairs.

Use only `templateId` values from template pages. Workflow entries are context; Java assembles dependencies and binds parameters. If needed, read pages in smaller parts or use the supplied `catalogReader` with `--type template --query <term> --limit 10` and follow `nextOffset`.

Save `{"selectedTemplateIds":[]}` with the selected IDs in `output/catalog-selection.json`. Leave the array empty when no authorized capability applies. Call `submit_and_exit` when available and correct any reported structural error.
