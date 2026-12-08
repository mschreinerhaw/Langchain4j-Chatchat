"""Observe complete Desktop artifacts independently of the native finish signal."""
from datetime import datetime, timezone
from hashlib import sha256
import json
from pathlib import Path
import re
import sys
from time import monotonic

from analysis_session_catalog import artifact, load, write

RESULT_TOOLS = (Path(__file__).resolve().parent.parent /
                "coding-agent-node/skills/dataset-oriented-analysis/template")


def python_receipts(profile):
    files = list(profile.glob("cline/data/sessions/*/*.messages.json"))
    if len(files) != 1:
        return []
    receipts = []
    for message in load(files[0])["messages"]:
        for part in message.get("content", []):
            if not isinstance(part, dict) or part.get("type") != "tool_result" or part.get("name") != "run_commands":
                continue
            for result in part.get("content", []):
                if (isinstance(result, dict) and result.get("success") is True
                        and re.search(r"\b(?:python(?:3|\.exe)?|py)\s+[^\r\n]*?\.py\b", result.get("query", ""), re.I)):
                    receipts.append(part.get("tool_use_id"))
    return receipts


def snapshot(workspace, contract):
    from PIL import Image
    result = artifact(workspace, contract["result"])
    data = result.read_bytes()
    document = json.loads(data.decode("utf-8-sig"), parse_constant=lambda value: int(value))
    if not isinstance(document, dict) or not all(field in document for field in contract["required_fields"]):
        raise ValueError("Incomplete result fields")
    for key, kind in contract.get("field_types", {}).items():
        if type(document[key]).__name__ != kind:
            raise ValueError("Result field type mismatch")
    for row in document.get("points", []):
        if not isinstance(row, dict) or contract.get("authorized_sources", {}).get(row.get("source_id")) != row.get("sourceSnapshotHash"):
            raise ValueError("Unbound source in result")
    if contract.get("authorized_sources") and (
        len(document.get("points", [])) != len(contract["authorized_sources"])
        or {row["source_id"] for row in document["points"]} != set(contract["authorized_sources"])
    ):
        raise ValueError("Incomplete declared sources")
    files = {contract["result"]: sha256(data).hexdigest()}
    if "metric_sources" in contract:
        if str(RESULT_TOOLS) not in sys.path:
            sys.path.insert(0, str(RESULT_TOOLS))
        from core.submit_result import validate_result
        validate_result(document, contract["metric_sources"], trusted_metrics=[])
        if not document["metrics"]:
            raise ValueError("A submitted result must include its declared measurements")
        receipt = artifact(workspace, result.with_suffix(".sha256.json").relative_to(workspace).as_posix())
        if load(receipt).get("sha256") != files[contract["result"]]:
            raise ValueError("Result receipt does not identify the current bytes")
        files[receipt.relative_to(workspace).as_posix()] = sha256(receipt.read_bytes()).hexdigest()
    for name in contract.get("attachments", []):
        file = artifact(workspace, name)
        content = file.read_bytes()
        if file.suffix.lower() == ".png":
            from io import BytesIO
            with Image.open(BytesIO(content)) as image:
                if image.format != "PNG":
                    raise ValueError("Attachment must be PNG")
                image.verify()
            with Image.open(BytesIO(content)) as image:
                image.load()
        elif file.suffix.lower() == ".json":
            if not isinstance(json.loads(content.decode("utf-8-sig")), (list, dict)):
                raise ValueError("Attachment JSON must be structured")
        files[name] = sha256(content).hexdigest()
    sources = sorted((workspace / "output/source").glob("*.py"))
    if not sources:
        raise ValueError("No Python source in output/source")
    for source in sources:
        name = source.relative_to(workspace).as_posix()
        files[name] = sha256(artifact(workspace, name).read_bytes()).hexdigest()
    return files


class Stable:
    def __init__(self, seconds=2):
        self.seconds = seconds
        self.previous = None
        self.since = 0

    def observe(self, files, now):
        if not files or self.previous != files:
            self.previous, self.since = files, now
            return False
        return now - self.since >= self.seconds


def watch(trial, contract, stop):
    stability = Stable()
    while not stop.is_set():
        fingerprints = None
        try:
            receipts = python_receipts(trial / "profile")
            if receipts:
                fingerprints = snapshot(trial / "A", contract)
        except (OSError, ValueError, KeyError, TypeError, SyntaxError):
            pass
        if stability.observe(fingerprints, monotonic()):
            write(trial / "artifact-ready.json", {
                "state": "ARTIFACT_READY", "observed_at": datetime.now(timezone.utc).isoformat(),
                "artifacts": fingerprints, "python_tool_call_ids": [item for item in receipts if item],
            })
            return
        stop.wait(0.5)
