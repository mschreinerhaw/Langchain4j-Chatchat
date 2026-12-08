from dataclasses import asdict


def aggregate(results):
    eligible = [row for row in results if row.status == "SUCCEEDED"]
    metrics = [metric for row in eligible for metric in row.metrics]
    ids = [metric["metricId"] for metric in metrics]
    if len(ids) != len(set(ids)):
        raise ValueError("Duplicate metricId across modules")
    document = {"modules": [asdict(row) for row in results]}
    if metrics:
        document["evidenceBoundResults"] = {"schemaVersion": "analysis.evidence-bound-results.v1", "metrics": metrics}
    return document
