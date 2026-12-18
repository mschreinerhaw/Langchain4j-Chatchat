---
name: catalog-selection
description: Select published templates or capabilities from the authorized catalog.
---

Read `catalog-manifest.json` and the relevant template pages. Use the original question and any interpretation, workflow, selected assets or collected evidence supplied by Runtime. Match the requested target, environment and data needs. In runtime-capabilities mode, select the smallest set that covers gaps in the configured workflow and include the executor when needed. Select DOCUMENT_SEARCH for requests that can be served by document evidence. Honor publisher-designated REQUIRED templates and avoid repeating successful template and asset pairs.

For runtime capabilities, use the catalog's roles, protocol families, asset types and declared discovery links to choose a compatible discovery and execution chain. Match the interpretation's literal asset keywords to the requested target. Keep the full asset name and instance suffix. Asset selection uses the authorized inventory returned by the chosen discovery capability.

For target-bound templates, check the asset binding first and the requested metric second. A matching operation on another cluster is out of scope, even if the requested target lacks data. Keep generic discovery capabilities available to resolve identities. For comparisons select evidence for each named target separately.

Use only `templateId` values from template pages. Workflow entries are context; Java assembles dependencies and binds parameters. If needed, read pages in smaller parts or use the supplied `catalogReader` with `--type template --query <term> --limit 10` and follow `nextOffset`.

Save `{"selectedTemplateIds":[]}` with the selected IDs in `output/catalog-selection.json`. Leave the array empty when no authorized capability applies. Call `submit_and_exit` when available and correct any reported structural error.
