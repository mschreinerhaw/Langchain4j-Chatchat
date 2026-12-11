---
name: template-parameter-extraction
description: Bind a published template's parameters to evidence in the user's original question.
---

Read `user-question.json` and `template-input.json`. Check all declared fields, including those with defaults. Keep supported values, exact field names, types and leading zeros. Put missing or ambiguous fields in `unresolved_parameters` and let Java apply published defaults. Use the temporal reference only when resolving explicit relative dates.

Each argument carries `value`, `source: "user_query"` and `evidence.quote` copied from the question. Add `evidence.interpretation: "model"` for normalized values. Use `parameterFeedback` to revisit reported fields.

Save one entry for the supplied template in `output/template-parameters.json`, even when no arguments are resolved. Use `submit_and_exit` when available.

```json
{"parameterProtocols":[{"protocol_version":"template_parameter_protocol_v2","template_id":"published-template-id","arguments":{},"unresolved_parameters":[]}]}
```
