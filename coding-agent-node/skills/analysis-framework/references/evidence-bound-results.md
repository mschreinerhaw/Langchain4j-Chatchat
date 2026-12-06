# Evidence-bound results

Provide an object with schemaVersion `analysis.evidence-bound-results.v1` and
a `metrics` array. Preserve an existing result document by putting that object
in `evidenceBoundResults`. Bind each existing `metrics` entry with a
`resultPointer` such as `/metrics/reading` in the existing JSON. In a standalone
result (top-level `schemaVersion` and a `metrics` array), omit `resultPointer`
unless the pointer actually resolves within that document. A metric ID is not
an array index. Each pointer can target a scalar or
an object with `value`, `unit` and `scope` (the metric's `timeScope`).

Read [the SDK-generated schema](evidence-bound-results.schema.json) before
writing a result. Its definitions contain the supported calculation types,
statuses, value types and observation scopes. The SDK can export the same
schema with `python3 -I -B -m analysis_sdk.bound_results --schema`.

For a verified metric, use its `metricId` as the Evidence Tool's `questionId`.
Use the checked statistic, version category, scope, time range and unit.
Use the matching receipt's evidence ID and the exact Catalog dataset reference
and snapshot hash. Then execute and check the calculation yourself.

```json
{
  "schemaVersion": "analysis.evidence-bound-results.v1",
  "metrics": [{
    "metricId": "reading",
    "metricDescription": "Reading at the time of the observation",
    "status": "VERIFIED",
    "value": 18,
    "valueType": "integer",
    "unit": "count",
    "sourceDataset": "<Catalog dataset reference>",
    "sourceField": "<verified source field>",
    "sourceSnapshotHash": "<actual SHA-256 from Catalog>",
    "evidenceReferences": ["dataset://<actual SHA-256 from Catalog>#snapshot"],
    "statisticType": "GAUGE",
    "timeScope": "CURRENT",
    "sampleTime": "<actual timestamp from Catalog>",
    "calculation": "FIELD_VALUE"
  }]
}
```

`FIELD_VALUE` checks a field from a single recorded row. `ROW_COUNT` checks the
number of records in a complete dataset at its declared snapshot time. It uses
`SNAPSHOT` for both `statisticType` and `timeScope`, `count` for `unit`, and no
`sourceField`. Preserve the source's scope when it returns an empty set.
Other calculations currently have no deterministic verifier in this contract.

For an unresolved metric, use a null `value` and a `missingReason`. Choose
`INSUFFICIENT_EVIDENCE`, `SOURCE_MISMATCH`, `SEMANTIC_UNKNOWN`, `DATA_MISSING`,
`NOT_OBSERVED` or `NOT_APPLICABLE` as appropriate. Keep valid metrics alongside it.
Only include source references that resolve to authorized input.
If the value type is unknown, omit `valueType` or set it to null.

Generate HTML metric cells from the same result data. Mark each core value with
`<span data-metric-id="reading" data-metric-status="VERIFIED">18</span>`.
For an unresolved metric, use its status and an em dash (`—`) in the cell.
Provide the missing reason and sampling scope in the surrounding text. Review the
report's narrative and charts against the structured data before submission.

Check the file locally with
`python3 -I -B -m analysis_sdk.bound_results --check output/result/result.json`.
`SHAPE_VALID` confirms the SDK's shape and conditional value rules. The
existing `prepare-delivery.py` also checks the shape of selected results.
Evidence and calculation checks still run in Worker preview and seal.

Select output files using `prepare-delivery.py`. If the Worker reports an
evidence error, use the indicated metric ID to revisit its source, calculation,
or report cell. A binding check confirms declared constraints and calculable
values. The independent business review checks whether the analysis answers the
user's question.

When the verified task Catalog includes `resultSchema.x-evidence-targets`, it
defines required core metrics by ID. Follow its declared statistic, version,
scope, unit, time interval and result pointer wherever specified. Keep an
unresolved required metric as null with its reason. Missing task declarations
cannot establish what statistical meaning the user intended.
