"""Serialize a candidate result. Independent verification is recorded by the harness."""
from datetime import date, datetime
from decimal import Decimal
from hashlib import sha256
import json
import math
import os
from pathlib import Path
from tempfile import NamedTemporaryFile

VERSION = "analysis-result.v1"


def json_value(value):
    if isinstance(value, Decimal):
        if not value.is_finite():
            raise ValueError("Use null for unavailable values")
        return str(value)
    if isinstance(value, (datetime, date)):
        return value.isoformat()
    raise TypeError(f"Unsupported result value type: {type(value).__name__}")


def validate_result(document, source_hashes, trusted_metrics=None):
    if not isinstance(document, dict) or document.get("version") != VERSION:
        raise ValueError("Invalid result version")
    if document.get("analysisStatus") not in {"COMPLETED", "PARTIAL"} or not isinstance(document.get("metrics"), dict):
        raise ValueError("Expected analysisStatus and metrics")
    if not isinstance(document.get("findings"), list) or not isinstance(document.get("limitations"), list):
        raise ValueError("Expected findings and limitations arrays")
    for metric_id, metric in document["metrics"].items():
        if not isinstance(metric_id, str) or not metric_id or not isinstance(metric, dict) or "value" not in metric:
            raise ValueError("Invalid metric")
        if metric.get("status") not in {"measured", "missing"} or (
            (metric["status"] == "missing") != (metric["value"] is None)
        ):
            raise ValueError("Use status=missing with value=null")
        value = metric["value"]
        if isinstance(value, float) and not math.isfinite(value):
            raise ValueError("Non-finite metric")
        source = metric.get("sourceDataset")
        digest = metric.get("sourceSnapshotHash")
        if source not in source_hashes or source_hashes[source] != digest:
            raise ValueError("Metric source is missing or does not match the trusted snapshot")
        if metric.get("evidenceReferences") != [f"dataset://{digest}#snapshot"]:
            raise ValueError("Invalid snapshot reference")
        if not all(isinstance(metric.get(field), str) and metric[field] for field in ("scope", "unit")):
            raise ValueError("Metric scope and unit are required")
    if trusted_metrics is not None:
        validate_confirmed(document.get("confirmed_metrics", []), trusted_metrics)


def validate_confirmed(claims, independently_confirmed):
    if not isinstance(claims, list):
        raise ValueError("Confirmed metrics must be an array")
    def fingerprint(claim):
        return json.dumps(claim, sort_keys=True, ensure_ascii=False, allow_nan=False, default=json_value)

    allowed = {fingerprint(claim) for claim in independently_confirmed}
    seen = set()
    for claim in claims:
        key = fingerprint(claim)
        if key not in allowed or key in seen:
            raise ValueError("Confirmed metric has no matching independent evidence")
        seen.add(key)


def atomic_json(path, document):
    payload = json.dumps(document, ensure_ascii=False, allow_nan=False, indent=2, default=json_value).encode("utf-8")
    path.parent.mkdir(parents=True, exist_ok=True)
    with NamedTemporaryFile(dir=path.parent, prefix=".pending-", delete=False) as handle:
        temporary = Path(handle.name)
        try:
            handle.write(payload)
            handle.flush()
            os.fsync(handle.fileno())
        except OSError:
            handle.close()
            temporary.unlink(missing_ok=True)
            raise
    try:
        temporary.replace(path)
    finally:
        temporary.unlink(missing_ok=True)
    return sha256(payload).hexdigest()


def submit(metrics, source, *, findings=None, limitations=None, status="COMPLETED",
           dimensions=None, destination=Path("output/result/result.json")):
    key, digest = source["datasetReference"], source["sha256"]
    bound = {}
    for metric_id, measurement in metrics.items():
        if "value" not in measurement:
            raise ValueError("Metric value is required; use null when missing")
        value = measurement["value"]
        bound[metric_id] = {**measurement, "status": "missing" if value is None else "measured",
                            "sourceDataset": key, "sourceSnapshotHash": digest,
                            "evidenceReferences": [f"dataset://{digest}#snapshot"]}
    document = {"version": VERSION, "analysisStatus": status, "metrics": bound,
                "dimensions": dimensions or {}, "findings": findings or [], "limitations": limitations or []}
    validate_result(document, {key: digest})
    digest = atomic_json(destination, document)
    atomic_json(destination.with_suffix(".sha256.json"), {"path": destination.name, "sha256": digest})
    return {"path": str(destination), "sha256": digest}


def submit_synthesis(document, policy, destination=Path("output/result/result.json")):
    if not isinstance(document, dict) or document.get("analysisStatus") not in {"PARTIAL", "COMPLETED"}:
        raise ValueError("Missing synthesis status")
    validate_confirmed(document.get("confirmed_metrics"), policy["independently_confirmed_metrics"])
    document = {**document, "version": VERSION}
    return {"path": str(destination), "sha256": atomic_json(destination, document)}
