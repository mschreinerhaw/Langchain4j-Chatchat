"""Sandbox entry point for a frozen, owner-authorized published program."""

import base64
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import sys
import tempfile
import time
from typing import Annotated, Literal

from analysis_sdk import AnalysisContext, AnalysisError, __version__
from pydantic import BaseModel, ConfigDict, Field, StringConstraints, ValidationError


class BoundDataset(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    dataset: Annotated[str, StringConstraints(min_length=1, max_length=240)]
    datasetReference: Annotated[str, StringConstraints(min_length=1, max_length=240)]
    requiredFields: Annotated[list[Annotated[str, StringConstraints(min_length=1, max_length=160)]], Field(max_length=32)]


class ExecutionRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    schemaVersion: Literal["native-analysis.v1"]
    analysisId: Annotated[str, StringConstraints(pattern=r"^[a-z0-9][a-z0-9-]{0,62}$")]
    version: Annotated[str, StringConstraints(pattern=r"^[0-9]{1,8}\.[0-9]{1,8}\.[0-9]{1,8}$")]
    sdkVersion: Annotated[str, StringConstraints(pattern=r"^[0-9]{1,8}\.[0-9]{1,8}\.[0-9]{1,8}$")]
    artifactSha256: Annotated[str, StringConstraints(pattern=r"^[a-f0-9]{64}$")]
    projectBase64: Annotated[str, StringConstraints(min_length=4, max_length=2 * 1024 * 1024)]
    inputs: Annotated[list[BoundDataset], Field(min_length=1, max_length=32)]
    parameters: Annotated[dict[Annotated[str, StringConstraints(pattern=r"^[A-Za-z][A-Za-z0-9_-]{0,63}$")],
                               Annotated[str, StringConstraints(max_length=256)]], Field(max_length=32)]
    invocationId: Annotated[str, StringConstraints(min_length=1, max_length=200)]


def sha(data):
    return hashlib.sha256(data).hexdigest()


def project_path(value):
    if not isinstance(value, str) or len(value) > 240 or not value.endswith(".py") or any(
        not re.fullmatch(r"[^\W.][\w.-]{0,100}", part) for part in value.split("/")
    ):
        raise AnalysisError("PROGRAM_PATH_INVALID", "Invalid Python project path")
    return value


def project_callable(encoded, expected, root):
    source = base64.b64decode(encoded, validate=True)
    if sha(source) != expected:
        raise AnalysisError("PROGRAM_HASH_MISMATCH", "Published package digest mismatch")
    project = json.loads(source)
    files = project["files"]
    entry = project_path(project["entryPath"])
    if not 1 <= len(files) <= 32:
        raise AnalysisError("PROGRAM_SIZE_LIMIT", "Expected a bounded Python project")
    used = set()
    size = 0
    for file in files:
        name = project_path(file["path"])
        data = file["content"].encode("utf-8")
        size += len(data)
        if size > 128_000 or name.casefold() in used:
            raise AnalysisError("PROGRAM_SIZE_LIMIT", "Source budget exceeded or duplicate project path")
        used.add(name.casefold())
        path = root / name
        path.parent.mkdir(exist_ok=True, parents=True)
        with path.open("xb") as handle:
            handle.write(data)
    sys.path.insert(0, str(root))
    analysis = runpy.run_path(str(root / entry)).get("run_analysis")
    if not callable(analysis):
        raise AnalysisError("PROGRAM_ENTRY_INVALID", "Missing run_analysis(context, datasets, parameters)")
    return analysis


def execute(workspace, path, expected_size, expected_sha, report_only):
    start = time.perf_counter_ns()
    if not re.fullmatch(r"input/data/[0-9]{1,2}/published-analysis-program\.json", path):
        raise AnalysisError("PROGRAM_PATH_INVALID", "Invalid immutable package path")
    with (workspace / path).open("rb") as stream:
        payload = stream.read(expected_size + 1)
    if len(payload) != expected_size or sha(payload) != expected_sha:
        raise AnalysisError("PROGRAM_BINDING_MISMATCH", "Published execution input differs from signed binding")
    request = ExecutionRequest.model_validate_json(payload).model_dump()
    if request["sdkVersion"] != __version__:
        raise AnalysisError("PROGRAM_SDK_MISMATCH", "Installed SDK does not match published program")
    ctx = AnalysisContext.from_task(workspace)
    datasets = {}
    evidence = []
    for entry in request["inputs"]:
        ref = entry["datasetReference"]
        frame = ctx.load_dataset(ref)
        if not {name.lower() for name in entry["requiredFields"]}.issubset(name.lower() for name in frame.columns):
            raise AnalysisError("SCHEMA_MISMATCH", "Published input columns changed")
        if entry["dataset"] in datasets:
            raise AnalysisError("SCHEMA_MISMATCH", "Duplicate published input role")
        datasets[entry["dataset"]] = frame
        evidence.append(ctx.evidence(ref))
    work = workspace / "work"
    work.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="published-analysis-", dir=work) as root:
        program = project_callable(request["projectBase64"], request["artifactSha256"], Path(root))
        result = program(ctx, datasets, request["parameters"])
    if not isinstance(result, dict) or not isinstance(result.get("reportMarkdown"), str) or not result["reportMarkdown"].strip():
        raise AnalysisError("RESULT_VALIDATION_ERROR", "Published program must return a report")
    if not isinstance(result.get("limitations"), list) or not all(isinstance(value, str) for value in result["limitations"]):
        raise AnalysisError("RESULT_VALIDATION_ERROR", "Published program must declare limitations")
    result["evidenceReferences"] = [item["datasetReference"] for item in evidence]
    report = (workspace / "output/report/report.md")
    report.parent.mkdir(exist_ok=True, parents=True)
    with report.open("x", encoding="utf-8") as handle:
        handle.write(result["reportMarkdown"])
    result_path = report
    if not report_only:
        ctx.write_result(result)
        result_path = workspace / "output/result/result.json"
    return {"schemaVersion": "native-analysis-receipt.v1", "status": "SUCCEEDED", "tool": "analysis.execute",
            "sdkVersion": __version__, "analysisId": request["analysisId"], "version": request["version"],
            "invocationId": request["invocationId"], "artifactSha256": request["artifactSha256"],
            "inputSnapshotVersion": ctx.snapshot_id, "inputs": evidence,
            "resultSha256": sha(result_path.read_bytes()), "durationMs": (time.perf_counter_ns() - start) // 1_000_000}


if __name__ == "__main__":
    try:
        receipt = execute(Path.cwd(), sys.argv[1], int(sys.argv[2]), sys.argv[3], sys.argv[4] == "report")
    except AnalysisError as error:
        receipt = {"schemaVersion": "native-analysis-receipt.v1", "status": "FAILED", "code": error.code}
    except ValidationError:
        receipt = {"schemaVersion": "native-analysis-receipt.v1", "status": "FAILED", "code": "PROGRAM_REQUEST_INVALID"}
    except Exception:
        receipt = {"schemaVersion": "native-analysis-receipt.v1", "status": "FAILED", "code": "PROGRAM_EXECUTION_FAILED"}
    with os.fdopen(3, "w", encoding="utf-8") as stream:
        json.dump(receipt, stream, allow_nan=False)
    raise SystemExit(0 if receipt["status"] == "SUCCEEDED" else 1)
