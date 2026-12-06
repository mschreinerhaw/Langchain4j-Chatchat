"""Validate evidence-bound results against task-owned snapshots and tool receipts."""

import argparse
from decimal import Decimal
from hashlib import sha256
from html.parser import HTMLParser
import json
from pathlib import Path, PurePosixPath
import re
import sys
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, ValidationError, model_validator

from .context import AnalysisContext, Digest, _decode, _safe_path
from .errors import AnalysisError
from .evidence import Candidate, Question, Statistic, Text, TimeScope, Version, inspect_evidence, instant

SCHEMA = "analysis.evidence-bound-results.v1"
TARGETS_KEY = "x-evidence-targets"
Status = Literal["VERIFIED", "INSUFFICIENT_EVIDENCE", "SOURCE_MISMATCH", "SEMANTIC_UNKNOWN",
                 "DATA_MISSING", "NOT_OBSERVED", "NOT_APPLICABLE"]


class Metric(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    metricId: Text
    metricDescription: Text
    status: Status
    verificationStatus: Status | None = None
    value: int | float | Decimal | str | bool | None
    valueType: Literal["integer", "number", "string", "boolean"] | None = None
    unit: Text | None = None
    evidenceReferences: list[Text] = Field(default_factory=list, max_length=1)
    sourceDataset: Text | None = None
    sourceAsset: Text | None = None
    sourceVersion: Text | None = None
    sourceSnapshotHash: Digest | None = None
    sourceField: Text | None = None
    statisticType: Statistic | None = None
    versionType: Version | None = None
    timeScope: TimeScope | None = None
    sampleTime: Text | None = None
    timeStart: Text | None = None
    timeEnd: Text | None = None
    calculation: Literal["FIELD_VALUE", "ROW_COUNT"] | None = None
    resultPointer: Text | None = None
    missingReason: Text | None = None

    @model_validator(mode="after")
    def check_shape(self):
        if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,95}", self.metricId):
            raise ValueError("Invalid metric identifier")
        if self.verificationStatus is not None and self.verificationStatus != self.status:
            raise ValueError("Conflicting metric statuses")
        if self.sampleTime is not None:
            instant(self.sampleTime)
        if self.status == "VERIFIED":
            if self.valueType is None or not same_value(self.value, self.value, self.valueType) or self.missingReason is not None or not self.calculation:
                raise ValueError("A verified metric requires a value and calculation")
            if not self.sourceDataset or not self.sourceSnapshotHash or not self.evidenceReferences:
                raise ValueError("A verified metric requires a bound snapshot reference")
            if not self.statisticType and not self.versionType:
                raise ValueError("A verified metric requires a statistic or version category")
            if (self.statisticType and not self.timeScope) or ((self.timeScope == "CURRENT" or self.versionType) and not self.sampleTime):
                raise ValueError("A verified metric requires its declared observation scope and, when applicable, sampling time")
            if self.calculation != "ROW_COUNT" and not self.sourceField:
                raise ValueError("A field calculation requires a source field")
            if self.calculation == "ROW_COUNT" and (self.sourceField is not None or self.unit != "count"
                    or self.statisticType != "SNAPSHOT" or self.timeScope != "SNAPSHOT" or not self.sampleTime
                    or self.versionType is not None):
                raise ValueError("A row count requires a declared dataset snapshot, sampling time and count units")
        elif self.value is not None or not self.missingReason:
            raise ValueError("An unresolved metric requires a null value and a reason")
        return self


class BoundResults(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    schemaVersion: Literal["analysis.evidence-bound-results.v1"]
    metrics: list[Metric] = Field(min_length=1, max_length=64)


def envelope(document):
    if isinstance(document, dict):
        if "evidenceBoundResults" in document:
            return BoundResults.model_validate(document["evidenceBoundResults"])
        if str(document.get("schemaVersion", "")).startswith("analysis.evidence-bound-results."):
            return BoundResults.model_validate(document)
    return None


def result_contract():
    """Generate the public shape from the same models used by both validators."""
    return {"$schema": "https://json-schema.org/draft/2020-12/schema", **BoundResults.model_json_schema()}


def shape_findings(error):
    findings = []
    for item in error.errors(include_url=False, include_context=False, include_input=False)[:8]:
        location = item["loc"]
        index = location[1] if len(location) >= 2 and location[0] == "metrics" and type(location[1]) is int else None
        field = location[2] if index is not None and len(location) == 3 else None
        finding = {"metricId": "$", "code": "INVALID_RESULT_CONTRACT"}
        if index is not None:
            finding["metricIndex"] = index
        if isinstance(field, str) and field in Metric.model_fields:
            finding["field"] = field
        findings.append(finding)
    return findings


def preflight(document):
    """Check structure without reading snapshots, results from tools, or private data."""
    try:
        bound = envelope(document)
    except ValidationError as error:
        return {"status": "FAILED", "findings": shape_findings(error)}
    if bound is None:
        return {"status": "NOT_APPLICABLE", "findings": []}
    findings = [{"metricId": metric, "code": code, "field": "resultPointer"}
                for metric, code in projection_errors(document, bound.metrics)]
    return {"status": "FAILED" if findings else "SHAPE_VALID", "findings": findings[:8]}


class MetricTarget(BaseModel):
    """A declaration supplied by the verified task catalog, never by a result file."""
    model_config = ConfigDict(extra="forbid", strict=True)
    statisticType: Statistic | None = None
    versionType: Version | None = None
    timeScope: TimeScope | None = None
    unit: Text | None = None
    timeStart: Text | None = None
    timeEnd: Text | None = None
    resultPointer: Text | None = None

    @model_validator(mode="after")
    def check_interval(self):
        if (self.timeStart is None) != (self.timeEnd is None) or (
            self.timeStart is not None and instant(self.timeStart) >= instant(self.timeEnd)
        ):
            raise ValueError("Invalid target time interval")
        return self


def declared_targets(ctx):
    raw = (ctx.result_schema or {}).get(TARGETS_KEY, {})
    if not isinstance(raw, dict) or len(raw) > 64:
        raise ValueError("Invalid evidence targets")
    return {name: MetricTarget.model_validate(constraints) for name, constraints in raw.items()}


def check_target(metric, target):
    for field, expected in target.model_dump(exclude_none=True).items():
        actual = getattr(metric, field)
        if field == "resultPointer":
            if actual != expected:
                return "UNBOUND_RESULT_PROJECTION"
        elif metric.status == "VERIFIED":
            if actual is None:
                return "SEMANTIC_UNKNOWN"
            if field in {"timeStart", "timeEnd"}:
                if instant(actual) != instant(expected):
                    return "SOURCE_MISMATCH"
            elif actual != expected:
                return "SOURCE_MISMATCH"
    return None


def same_value(expected, actual, kind):
    if kind == "number":
        numeric = (int, float, Decimal)
        if type(expected) not in numeric or type(actual) not in numeric:
            return False
        return Decimal(str(expected)).is_finite() and Decimal(str(actual)).is_finite() and Decimal(str(expected)) == Decimal(str(actual))
    types = {"boolean": bool, "integer": int, "string": str}
    return type(expected) is types[kind] and type(actual) is types[kind] and expected == actual


def check_source(ctx, metric):
    if not metric.sourceDataset:
        return None, "REFERENCE_UNVERIFIED" if metric.evidenceReferences or metric.sourceSnapshotHash else None
    try:
        entry = ctx.verify_snapshot(metric.sourceDataset)
    except (AnalysisError, OSError):
        return None, "REFERENCE_UNVERIFIED"
    expected = f"dataset://{entry.sha256}#snapshot"
    if metric.evidenceReferences and metric.evidenceReferences != [expected] or (
        metric.sourceSnapshotHash is not None and metric.sourceSnapshotHash != entry.sha256
    ):
        return None, "REFERENCE_UNVERIFIED"
    source = entry.semantics.get("source") or {}
    if metric.sourceAsset is not None and metric.sourceAsset != source.get("assetId") or (
        metric.sourceVersion is not None and metric.sourceVersion != source.get("assetVersion")
    ):
        return None, "SOURCE_METADATA_MISMATCH"
    return entry, None


def check_observation(ctx, metric, entry, receipts):
    question = Question(questionId=metric.metricId, targetConcept=metric.metricDescription,
                        targetStatisticType=metric.statisticType, targetVersionKind=metric.versionType,
                        targetTimeScope=metric.timeScope, targetUnit=metric.unit, targetTimeStart=metric.timeStart,
                        targetTimeEnd=metric.timeEnd, candidateSources=[Candidate(datasetReference=entry.id,
                            fieldName=metric.sourceField, evidenceReference=metric.evidenceReferences[0])])
    # Match the tool request constraints. The outer Worker supplies only host-journal receipts.
    keys = {"targetStatisticType", "targetVersionKind", "targetTimeScope", "targetUnit", "targetTimeStart", "targetTimeEnd"}
    required = question.model_dump(include=keys, exclude_none=True)
    observed = False
    for row in receipts:
        request = row["request"]
        if request.get("questionId") != metric.metricId or any(request.get(key) != val for key, val in required.items()):
            continue
        candidates = request.get("candidateSources", [])
        for result in row["result"].get("candidates", []):
            index = result.get("candidate")
            if type(index) is not int or not 1 <= index <= len(candidates):
                continue
            chosen = candidates[index - 1]
            if (chosen.get("datasetReference") == entry.id and chosen.get("fieldName") == metric.sourceField
                and result.get("status") == "MATCH" and result.get("evidenceId") == metric.evidenceReferences[0]):
                observed = True
    direct = inspect_evidence(ctx, question)["candidateSources"][0]
    if direct["evidenceStatus"] == "MISMATCH":
        return "SOURCE_MISMATCH"
    if direct["evidenceStatus"] != "MATCH":
        return "SEMANTIC_UNKNOWN"
    if metric.sampleTime is not None:
        if not direct["sampleTime"] or instant(metric.sampleTime) != instant(direct["sampleTime"]):
            return "SAMPLE_TIME_UNVERIFIED"
    return None if observed else "TRUSTED_TOOL_CHECK_MISSING"


def check_calculation(ctx, metric, entry):
    try:
        frame = ctx.load_dataset(entry.id, required_fields=(metric.sourceField,) if metric.sourceField else ())
        if frame.height != entry.row_count:
            return "RECORD_COUNT_MISMATCH"
        if metric.calculation == "ROW_COUNT":
            actual = frame.height
            if actual == 0 and entry.status != "VERIFIED_EMPTY_SNAPSHOT":
                return "EMPTY_SNAPSHOT_UNCONFIRMED"
        else:
            values = frame[metric.sourceField].to_list()
            if len(values) != 1 or values[0] is None:
                return "CALCULATION_NOT_VERIFIABLE"
            actual = values[0]
        return None if same_value(metric.value, actual, metric.valueType) else "COMPUTED_VALUE_MISMATCH"
    except (AnalysisError, OSError, ValueError, TypeError, ArithmeticError):
        return "CALCULATION_NOT_VERIFIABLE"


def _pointer(document, reference):
    if not reference.startswith("/") or re.search(r"~(?![01])", reference):
        raise ValueError("Malformed result pointer")
    for part in reference[1:].split("/"):
        if not isinstance(document, dict):
            raise ValueError("Result pointer must address an object field")
        document = document[part.replace("~1", "/").replace("~0", "~")]
    return document


def _value_agrees(metric, actual):
    if metric.status != "VERIFIED":
        return actual is None
    return same_value(metric.value, actual, metric.valueType)


def projection_errors(document, metrics):
    errors = []
    pointers = set()
    for metric in metrics:
        if metric.resultPointer:
            if metric.resultPointer in pointers or metric.resultPointer.startswith(("/evidenceBoundResults", "/schemaVersion")):
                errors.append((metric.metricId, "INVALID_RESULT_POINTER"))
            pointers.add(metric.resultPointer)
            try:
                actual = _pointer(document, metric.resultPointer)
                if isinstance(actual, dict):
                    scope = actual.get("scope")
                    if isinstance(scope, str):
                        scope = scope.upper()
                    if "value" not in actual or actual.get("unit") != metric.unit or scope != metric.timeScope:
                        errors.append((metric.metricId, "RESULT_PRESENTATION_MISMATCH"))
                    actual = actual.get("value")
                if not _value_agrees(metric, actual):
                    errors.append((metric.metricId, "RESULT_VALUE_MISMATCH"))
            except (KeyError, ValueError):
                errors.append((metric.metricId, "INVALID_RESULT_POINTER"))
    if "evidenceBoundResults" in document:
        legacy = document.get("metrics", {})
        if not isinstance(legacy, dict):
            errors.append(("$", "RESULT_PROJECTION_INVALID"))
        else:
            remaining = {f"/metrics/{k.replace('~', '~0').replace('/', '~1')}" for k in legacy} - pointers
            if remaining:
                errors.append(("$", "UNBOUND_RESULT_PROJECTION"))
    return errors


def check_metrics(ctx, document, metrics, receipts, targets):
    errors = projection_errors(document, metrics)
    known = set()
    for metric in metrics:
        if metric.metricId in known:
            errors.append((metric.metricId, "DUPLICATE_METRIC"))
        known.add(metric.metricId)
        if metric.metricId in targets:
            try:
                target_code = check_target(metric, targets[metric.metricId])
            except ValueError:
                target_code = "SEMANTIC_UNKNOWN"
            if target_code:
                errors.append((metric.metricId, target_code))
        entry, code = check_source(ctx, metric)
        if code:
            errors.append((metric.metricId, code))
        elif metric.status == "VERIFIED":
            try:
                code = check_observation(ctx, metric, entry, receipts) or check_calculation(ctx, metric, entry)
            except (ValueError, TypeError):
                code = "SEMANTIC_UNKNOWN"
            if code:
                errors.append((metric.metricId, code))
    return errors


class MetricCells(HTMLParser):
    """Recognize the explicitly marked, visible metric cells in the HTML contract."""

    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.cells = []
        self.cell = None
        self.invalid = False

    def handle_starttag(self, tag, attrs):
        marked = [value for key, value in attrs if key == "data-metric-id"]
        if self.cell is not None:
            self.invalid = True
        if marked:
            if tag != "span" or len(marked) != 1 or len(dict(attrs)) != len(attrs) or "hidden" in dict(attrs):
                self.invalid = True
            self.cell = (marked[0], dict(attrs).get("data-metric-status"), [])

    def handle_data(self, data):
        if self.cell:
            self.cell[2].append(data)

    def handle_endtag(self, tag):
        if self.cell and tag == "span":
            name, status, contents = self.cell
            self.cells.append((name, status, "".join(contents).strip()))
            self.cell = None


def report_errors(html, metrics):
    parser = MetricCells()
    parser.feed(html)
    parser.close()
    if parser.invalid or parser.cell is not None:
        return [("$", "INVALID_REPORT_METRIC_CELL")]
    by_id = {metric.metricId: metric for metric in metrics}
    errors = []
    seen = set()
    for name, status, rendered in parser.cells:
        metric = by_id.get(name)
        if not metric or metric.status != status:
            errors.append(("$", "REPORT_METRIC_STATUS_MISMATCH"))
            continue
        seen.add(name)
        if status == "VERIFIED":
            expected = (json.dumps(metric.value) if isinstance(metric.value, bool) else str(metric.value))
        else:
            expected = "—"
        if rendered != expected:
            errors.append((name, "REPORT_METRIC_VALUE_MISMATCH"))
    if seen != set(by_id):
        errors.append(("$", "REPORT_METRIC_COVERAGE_MISMATCH"))
    return errors


def artifact_bytes(ctx, artifact, limit):
    name = artifact["path"]
    path = _safe_path(ctx.workspace, name, prefix=PurePosixPath(name).parts[0])
    if artifact["size"] > limit:
        raise ValueError("Evidence artifact exceeds read limit")
    with path.open("rb") as source:
        data = source.read(artifact["size"] + 1)
    if len(data) != artifact["size"] or sha256(data).hexdigest() != artifact["sha256"]:
        raise ValueError("Evidence artifact changed since inventory")
    return data


def validate_delivery(ctx, artifacts, receipts, required=False):
    findings = []
    metrics = []
    reports = []
    legacy_results = 0
    targets = declared_targets(ctx)
    required = required or bool(targets)
    for artifact in artifacts:
        kind, name = artifact["type"], artifact["path"]
        if kind not in {"RESULT", "REPORT"}:
            continue
        if kind == "REPORT":
            if name.lower().endswith(".html"):
                reports.append(artifact)
            continue
        try:
            document = _decode(artifact_bytes(ctx, artifact, 8 * 1024 * 1024))
            bound = envelope(document)
        except ValidationError as error:
            findings.extend({"path": name, **finding} for finding in shape_findings(error))
            continue
        except (ValueError, RecursionError):
            findings.append({"path": name, "metricId": "$", "code": "INVALID_RESULT_CONTRACT"})
            continue
        if bound is None:
            legacy_results += 1
            continue
        metrics.extend(bound.metrics)
        findings.extend({"path": name, "metricId": metric, "code": code}
                        for metric, code in check_metrics(ctx, document, bound.metrics, receipts, targets))
    if ((required or metrics) and legacy_results) or (required and not metrics):
        findings.append({"metricId": "$", "code": "BOUND_RESULTS_REQUIRED"})
    metric_ids = {metric.metricId for metric in metrics}
    findings.extend({"metricId": name, "code": "TARGET_METRIC_MISSING"} for name in sorted(targets.keys() - metric_ids))
    if len(metric_ids) != len(metrics):
        findings.append({"metricId": "$", "code": "DUPLICATE_METRIC"})
    if metrics:
        for artifact in reports:
            name = artifact["path"]
            try:
                errors = report_errors(artifact_bytes(ctx, artifact, 32 * 1024 * 1024).decode("utf-8"), metrics)
            except (OSError, AnalysisError, ValueError):
                errors = [("$", "REPORT_CONTENT_UNREADABLE")]
            findings.extend({"path": name, "metricId": metric, "code": code} for metric, code in errors)
    return {"status": "FAILED" if findings else "PASSED" if metrics else "NOT_APPLICABLE",
            "metricCount": len(metrics), "verifiedMetrics": sum(metric.status == "VERIFIED" for metric in metrics) if not findings else 0,
            "findings": findings[:32]}


def main():
    """Worker entry point. The host supplies the inventory and trusted journal projection."""
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--catalog")
    mode.add_argument("--schema", action="store_true")
    mode.add_argument("--check", type=Path)
    args = parser.parse_args()
    try:
        if args.schema:
            print(json.dumps(result_contract(), ensure_ascii=False, indent=2, sort_keys=True))
            return 0
        if args.check is not None:
            with args.check.open("rb") as handle:
                wire = handle.read(8 * 1024 * 1024 + 1)
            if len(wire) > 8 * 1024 * 1024:
                return 2
            result = preflight(_decode(wire))
            print(json.dumps(result))
            return 1 if result["status"] == "FAILED" else 0
        supplied = sys.stdin.buffer.read(1048577)
        if len(supplied) > 1048576:
            return 2
        request = _decode(supplied)
        manifest = sha256(Path("input/manifest.json").read_bytes()).hexdigest()
        receipts = [row for row in request["receipts"] if row["manifestSha256"] == manifest]
        ctx = AnalysisContext.from_manifest(args.catalog)
        required = request.get("required") is True or "evidenceBoundResults" in (ctx.result_schema or {}).get("required", []) or bool(declared_targets(ctx))
        result = validate_delivery(ctx, request["artifacts"], receipts, required=required)
        print(json.dumps(result, ensure_ascii=False, separators=(",", ":")))
        return 0
    except (AnalysisError, ValidationError, ValueError, KeyError, OSError, TypeError, RecursionError):
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
