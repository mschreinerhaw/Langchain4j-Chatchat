---
name: catalog-selection
description: Select published templates or capabilities from the authorized catalog.
---

Read `catalog-manifest.json` and the relevant template pages. Use the original question and any interpretation, workflow, selected assets or collected evidence supplied by Runtime. Match the requested target, environment and data needs. Treat names of environments, distributions and instances as constraints. Compare each candidate's ID, title and description against the original question. Exclude conflicting targets even if the description recommends that template. Prefer exact matches. A generic template may be eligible if compatible, but an unqualified name alone cannot prove the source identity.

In runtime-capabilities mode, select the smallest set that covers gaps in the configured workflow and include the executor when needed. Select DOCUMENT_SEARCH for requests that can be served by document evidence. Select only templates needed for the current request within the authorized publication. Leave the selection empty when supplied inputs suffice or the request excludes these sources. Avoid repeating successful template and asset pairs.

For runtime capabilities, use the catalog's roles, protocol families, asset types and declared discovery links to choose a compatible discovery and execution chain. Match the interpretation's literal asset keywords to the requested target. Keep the full asset name and instance suffix. Asset selection uses the authorized inventory returned by the chosen discovery capability.

Check source bindings, parameter scope and output meaning independently. A compatible schema alone cannot establish relevance. Shared sources are eligible when parameters or returned fields allow the requested subset to be verified. Keep discovery capabilities available to resolve identities.

Use only `templateId` values from template pages. Workflow entries are context; Java assembles dependencies and binds parameters. If needed, read pages in smaller parts or use the supplied `catalogReader` with `--type template --query <term> --limit 10` and follow `nextOffset`.

Save `{"selectedTemplateIds":[]}` with the selected IDs in `output/catalog-selection.json`. Leave the array empty when no authorized capability applies. Call `submit_and_exit` when available and correct any reported structural error.
