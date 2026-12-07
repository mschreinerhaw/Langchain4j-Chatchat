# Check candidate evidence

Use the native `analysis__analyze_evidence` tool when the task exposes it. The
tool takes the question object below directly and returns a structured result
for each candidate. Match candidate numbers to the order you supplied. Use
`nextAction` when a declaration is insufficient or a source conflicts.
The SDK command below is available for task-local Python workflows.

Use the signed Catalog to find dataset references. Keep the request in `work/`.
Select the source and field yourself. Omit `evidenceReference` and let the SDK
resolve it from the task inventory. For a dataset-level check, omit `fieldName`.
Use a declared `targetStatisticType` of `GAUGE`, `COUNTER`, `INTERVAL`, `SNAPSHOT`
or `HISTOGRAM`. For version questions, `targetVersionKind` supports
`INSTANCE_RUNTIME`, `DATABASE_PRODUCT`, `DATA_STRUCTURE`, `SCHEMA`, `ASSET`,
`SNAPSHOT` and `TEMPLATE`. The optional `targetTimeScope` supports `CURRENT`,
`REALTIME`, `CUMULATIVE`, `INTERVAL` and `SNAPSHOT`. Include only the constraints
the question needs. `targetUnit` compares the producer's unit exactly.

```json
{
  "questionId": "q1",
  "targetConcept": "water usage during the reporting period",
  "targetStatisticType": "INTERVAL",
  "targetTimeScope": "INTERVAL",
  "targetTimeStart": "2026-01-01T00:00:00Z",
  "targetTimeEnd": "2026-02-01T00:00:00Z",
  "targetUnit": "m3",
  "candidateSources": [{
    "datasetReference": "use the exact Catalog reference",
    "fieldName": "volume",
    "selectionReason": "Check the declared billing-period measure"
  }]
}
```

```sh
python3 -I -B -m analysis_sdk.evidence --request work/question.json
```

Run the command directly, one candidate at a time in a restricted terminal, so
the terminal preserves its exit code.
Exit 0 means every checked candidate matched the requested constraints, 3 means a
known conflict or an unverified source, 4 means unresolved evidence, and 2 means
the request or inventory could not be read or validated. The detailed report is
private at `work/evidence-check.json`; it stays subject to task disclosure policy.
Specify `--output work/q1-check.json` to keep several reports. A version question
can set `targetVersionKind` instead of `targetStatisticType`. Supply the earlier
request with `--previous`. Exit 5 means a previously selected source and field
remain unresolved with the same requirements. Check another source or report
insufficient evidence before rerunning the analysis.

The checker uses the authorized inventory and snapshot hash. It checks declared
types and exact units, uses explicit timezone offsets for time-range coverage,
and distinguishes a verified empty snapshot from a missing observation. It
leaves undocumented semantics unknown. A compatible source still requires
checking its meaning for the question, reading the permitted evidence, running
the analysis, and verifying the actual result. Keep evidence checks separate
from formal deliverables unless the task requests them.
