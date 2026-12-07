"""Compare a proposed source with an analysis question using verified task metadata."""

import argparse
from datetime import datetime
import json
from pathlib import Path
from typing import Annotated, Literal

from pydantic import BaseModel, ConfigDict, Field, StringConstraints, ValidationError, model_validator

from .context import AnalysisContext, _decode, _safe_path
from .errors import AnalysisError

Text = Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=512)]
Statistic = Literal["GAUGE", "COUNTER", "INTERVAL", "SNAPSHOT", "HISTOGRAM"]
Version = Literal["INSTANCE_RUNTIME", "DATABASE_PRODUCT", "DATA_STRUCTURE", "SCHEMA", "ASSET", "SNAPSHOT", "TEMPLATE"]
TimeScope = Literal["CURRENT", "REALTIME", "CUMULATIVE", "INTERVAL", "SNAPSHOT"]


class Candidate(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    datasetReference: Text
    fieldName: Text | None = None
    evidenceReference: Text | None = None
    selectionReason: Text | None = None


class Question(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    questionId: Text
    targetConcept: Text
    targetStatisticType: Statistic | None = None
    targetVersionKind: Version | None = None
    targetTimeScope: TimeScope | None = None
    targetTimeStart: Text | None = None
    targetTimeEnd: Text | None = None
    targetUnit: Text | None = None
    candidateSources: list[Candidate] = Field(min_length=1, max_length=32)

    @model_validator(mode="after")
    def validate_time_range(self):
        if self.targetTimeStart is not None:
            if self.targetTimeEnd is None or instant(self.targetTimeStart) >= instant(self.targetTimeEnd):
                raise ValueError("Expected an increasing timezone-qualified time range")
        elif self.targetTimeEnd is not None:
            raise ValueError("Expected both time boundaries")
        return self


def instant(value):
    time = datetime.fromisoformat(value)
    if time.utcoffset() is None:
        raise ValueError("Expected a timezone-qualified time")
    return time


def mapping(value):
    return value if isinstance(value, dict) else {}


def check(expected, declared):
    if declared is None or declared == "UNKNOWN":
        return "UNKNOWN"
    return "MATCH" if expected == declared else "MISMATCH"


def check_range(question, scope):
    lower, upper = scope.get("timeStart"), scope.get("timeEnd")
    if not isinstance(lower, str) or not isinstance(upper, str):
        return "UNKNOWN"
    try:
        start, end = instant(lower), instant(upper)
    except ValueError:
        return "UNKNOWN"
    if start >= end:
        return "UNKNOWN"
    covered = start <= instant(question.targetTimeStart) < instant(question.targetTimeEnd) <= end
    return "MATCH" if covered else "MISMATCH"


def combine(values):
    if "MISMATCH" in values:
        return "MISMATCH"
    if not values or "UNKNOWN" in values:
        return "UNKNOWN"
    return "MATCH"


def _candidate(ctx, question, candidate, cache):
    result = {"datasetReference": candidate.datasetReference, "fieldName": candidate.fieldName,
              "selectionReason": candidate.selectionReason, "evidenceReference": None,
              "sourceTemplateId": None, "sourceVersion": None, "templateVersion": None,
              "physicalType": None, "declaredSemantic": None, "declaredStatisticType": "UNKNOWN",
              "declaredVersionKind": "UNKNOWN", "sampleTime": None, "timeScope": None, "unit": None,
              "nullState": "UNKNOWN", "sourceCompleteness": "UNKNOWN", "checks": {}}
    diagnostics = []
    if candidate.datasetReference not in cache:
        try:
            cache[candidate.datasetReference] = ctx.verify_snapshot(candidate.datasetReference)
        except (AnalysisError, OSError):
            cache[candidate.datasetReference] = None
    entry = cache[candidate.datasetReference]
    if entry is None:
        diagnostics.append("SOURCE_NOT_VERIFIED")
    else:
        ref = f"dataset://{entry.sha256}#snapshot"
        if candidate.evidenceReference is not None and candidate.evidenceReference != ref:
            diagnostics.append("EVIDENCE_REFERENCE_NOT_BOUND")
    if diagnostics:
        return {**result, "evidenceStatus": "MISMATCH", "diagnostics": diagnostics}

    semantic = entry.semantics
    dataset = mapping(semantic.get("declarations"))
    field = mapping(mapping(semantic.get("fields")).get(candidate.fieldName))
    declared = mapping(field.get("declaration")) if candidate.fieldName else dataset
    if candidate.fieldName is not None and field.get("semanticStatus") != "DECLARED":
        declared = {}
    source = mapping(semantic.get("source"))
    acquisition = mapping(semantic.get("acquisition"))
    statistic = declared.get("statisticKind", "UNKNOWN")
    version = declared.get("versionKind", "UNKNOWN")
    statuses = {"DELIVERED_SNAPSHOT": "COMPLETE", "VERIFIED_EMPTY_SNAPSHOT": "COMPLETE",
                "SOURCE_INCOMPLETE": "INCOMPLETE", "FAILED": "UNAVAILABLE", "MISSING": "UNAVAILABLE",
                "UNAVAILABLE": "UNAVAILABLE"}
    complete = statuses.get(entry.status, "UNKNOWN")
    null_state = {"OBSERVED": "OBSERVED_NON_NULL", "NO_NON_NULL_VALUES": "NO_NON_NULL_OBSERVATIONS"}.get(
        field.get("observationStatus"), "UNKNOWN")
    if complete == "UNAVAILABLE":
        null_state = "SOURCE_UNAVAILABLE"
    elif entry.status == "VERIFIED_EMPTY_SNAPSHOT" and entry.row_count == 0:
        null_state = "VERIFIED_EMPTY"
    elif candidate.fieldName is not None and not field and candidate.fieldName not in entry.fields:
        null_state = "FIELD_NOT_IN_CATALOG"
    time_scope = declared.get("timeScope", dataset.get("timeScope"))
    checks = result["checks"]
    constraints = (("statisticType", question.targetStatisticType, statistic),
                   ("versionKind", question.targetVersionKind, version),
                   ("timeScope", question.targetTimeScope, time_scope), ("unit", question.targetUnit, declared.get("unit")))
    for name, expected, actual in constraints:
        if expected is not None:
            checks[name] = check(expected, actual)
    if question.targetTimeScope == "REALTIME":
        checks["timeScope"] = "MISMATCH"
    if question.targetTimeStart is not None:
        checks["timeRange"] = check_range(question, dataset | declared)
    for name, status in checks.items():
        if status != "MATCH":
            diagnostics.append(f"{name}:{status}")
    state = combine(list(checks.values()))
    if complete in ("INCOMPLETE", "UNAVAILABLE"):
        state = "MISMATCH"
        diagnostics.append("SOURCE_" + complete)
    elif complete == "UNKNOWN" or null_state == "FIELD_NOT_IN_CATALOG":
        state = combine([state, "UNKNOWN"])
        diagnostics.append("SOURCE_COVERAGE_NOT_ESTABLISHED")
    return {**result, "evidenceReference": ref, "sourceTemplateId": dataset.get("sourceTemplateId"),
            "sourceVersion": source.get("assetVersion"), "templateVersion": acquisition.get("releaseId"),
            "physicalType": field.get("physicalType", field.get("observedTypes")),
            "declaredSemantic": declared.get("description"), "declaredStatisticType": statistic,
            "declaredVersionKind": version, "sampleTime": declared.get("sampledAt", dataset.get("sampledAt")),
            "timeScope": time_scope, "unit": declared.get("unit"), "nullState": null_state,
            "sourceCompleteness": complete, "evidenceStatus": state, "diagnostics": diagnostics}


def _selection(candidate):
    return candidate.datasetReference, candidate.fieldName


def inspect_evidence(ctx, question, previous=None):
    """Return provenance and constraint results. Candidate text never establishes provenance."""
    if ctx.snapshot_id is None:
        raise AnalysisError("EVIDENCE_UNBOUND", "Evidence checks require an inventory bound to a task snapshot")
    cache = {}
    candidates = [_candidate(ctx, question, source, cache) for source in question.candidateSources]
    requirements = {"candidateSources", "questionId"}
    if previous is not None and previous.model_dump(exclude=requirements) == question.model_dump(exclude=requirements):
        previous_selections = {_selection(source) for source in previous.candidateSources}
        for source, result in zip(question.candidateSources, candidates):
            if result["evidenceStatus"] != "MATCH" and _selection(source) in previous_selections:
                result["diagnostics"].append("UNCHANGED_UNRESOLVED_EVIDENCE: verify the source or report insufficient evidence")
    return {**question.model_dump(exclude={"candidateSources"}), "schemaVersion": "analysis.evidence-check.v1",
            "inputSnapshotVersion": ctx.snapshot_id, "candidateSources": candidates}


def _read_request(ctx, relative):
    path = _safe_path(ctx.workspace, relative, prefix="work")
    if not path.is_file():
        raise ValueError("Evidence request must be a regular file")
    with path.open("rb") as file:
        body = file.read(65537)
    if len(body) > 65536:
        raise ValueError("Evidence request exceeds 64 KiB")
    return Question.model_validate(_decode(body))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--request", required=True, help="Task-local work/ JSON file describing one question")
    parser.add_argument("--previous", help="Previous work/ JSON request, for an optional repeat diagnostic")
    parser.add_argument("--output", default="work/evidence-check.json")
    args = parser.parse_args()
    try:
        ctx = AnalysisContext.from_task(Path.cwd())
        question = _read_request(ctx, args.request)
        previous = _read_request(ctx, args.previous) if args.previous else None
        result = inspect_evidence(ctx, question, previous)
        ctx.write_result(result, path=args.output, exploration=True)
    except (AnalysisError, OSError, ValidationError, ValueError):
        return 2
    statuses = [source["evidenceStatus"] for source in result["candidateSources"]]
    # Only a fixed outcome reaches terminal diagnostics. The evidence record stays private.
    if "MATCH" not in statuses and any(
        any(item.startswith("UNCHANGED_UNRESOLVED_EVIDENCE:") for item in source["diagnostics"])
        for source in result["candidateSources"]
    ):
        return 5
    return {"MATCH": 0, "MISMATCH": 3, "UNKNOWN": 4}[combine(statuses)]


if __name__ == "__main__":
    raise SystemExit(main())
