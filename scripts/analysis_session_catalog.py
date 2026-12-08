"""Validate plans and register genuine, independently assessed artifacts for Desktop trials."""
import argparse
from collections import Counter
from graphlib import TopologicalSorter
from hashlib import sha256
import json
from pathlib import Path
import re

STATES = {"SUCCEEDED", "ARTIFACT_READY", "FAILED", "TIMED_OUT", "CANCELLED", "NOT_RUN", "PARTIAL", "BLOCKED"}
VALIDATIONS = {"PASSED", "FAILED", "UNASSESSED"}


def load(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def write(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2, allow_nan=False), encoding="utf-8")


def digest(path):
    return sha256(path.read_bytes()).hexdigest()


def artifact(root, name):
    path = (root / name).resolve(strict=True)
    if not path.is_relative_to(root.resolve()) or not path.is_file():
        raise ValueError("Artifact must resolve to a file in the session workspace")
    return path


def validate_plan(plan, authorized):
    tasks = plan["tasks"]
    if not isinstance(tasks, list) or not 1 <= len(tasks) <= 32:
        raise ValueError("Expected between one and 32 tasks")
    lookup = {}
    fields = ("source_dataset_ids", "expected_metrics", "dimensions", "depends_on")
    for task in tasks:
        key = task["task_id"]
        if not isinstance(key, str) or not re.fullmatch(r"[A-Za-z0-9_-]{1,40}", key) or key in lookup:
            raise ValueError("Invalid or duplicate task ID")
        objective = task["objective"]
        if not isinstance(objective, str) or not objective.strip() or len(objective) > 1200:
            raise ValueError("Invalid task objective")
        for field in fields:
            items = task[field]
            if not isinstance(items, list) or not all(isinstance(item, str) and item.strip() for item in items):
                raise ValueError(f"{key}: invalid {field}")
            if len(set(items)) != len(items):
                raise ValueError(f"{key}: duplicate values in {field}")
        sources = set(task["source_dataset_ids"])
        if not sources or not sources <= authorized:
            raise ValueError(f"{key}: invalid source dataset scope")
        if "seconds" in task and (type(task["seconds"]) is not int or not 1 <= task["seconds"] <= 540):
            raise ValueError(f"{key}: invalid execution budget")
        lookup[key] = task
    graph = {key: task["depends_on"] for key, task in lookup.items()}
    if any(not set(edges) <= lookup.keys() for edges in graph.values()):
        raise ValueError("Unknown task dependency")
    order = list(TopologicalSorter(graph).static_order())
    return [lookup[key] for key in order]


def register(task, receipt, workspace, published, assessment=None):
    if receipt.get("task_id", task["task_id"]) != task["task_id"]:
        raise ValueError("Execution receipt identifies a different task")
    state = receipt["status"]
    if state not in STATES:
        raise ValueError("Unknown independent execution state")
    row = {**{key: task[key] for key in ("task_id", "objective", "source_dataset_ids")},
           "status": state, "available_metrics": [], "result_path": None, "source_code_path": None,
           "result_sha256": None, "dimensions": [], "limitations": receipt.get("limitations", []),
           "validation_status": "UNASSESSED"}
    if receipt.get("source"):
        file = artifact(workspace, receipt["source"])
        rel = Path("sources") / f'{task["task_id"]}.py'
        (published / rel).parent.mkdir(parents=True, exist_ok=True)
        (published / rel).write_bytes(file.read_bytes())
        row["source_code_path"] = rel.as_posix()
    if not receipt.get("result"):
        if state in {"SUCCEEDED", "ARTIFACT_READY"}:
            raise ValueError("A successful task requires a result artifact")
        return row
    result = artifact(workspace, receipt["result"])
    content = result.read_bytes()
    hashed = sha256(content).hexdigest()
    payload = json.loads(content.decode("utf-8-sig"))
    if not isinstance(payload, dict):
        raise ValueError("Analysis result must be a JSON object")
    if assessment:
        if assessment.get("result_sha256") != hashed or assessment.get("status") not in VALIDATIONS:
            raise ValueError("Independent assessment does not identify this result")
        row["validation_status"] = assessment["status"]
    rel = Path("results") / f'{task["task_id"]}.json'
    (published / rel).parent.mkdir(parents=True, exist_ok=True)
    (published / rel).write_bytes(content)
    row.update(result_path=rel.as_posix(), result_sha256=hashed)
    envelope = payload.get("evidenceBoundResults")
    metrics = payload.get("metrics", envelope.get("metrics", []) if isinstance(envelope, dict) else [])
    if isinstance(metrics, dict):
        row["available_metrics"] = sorted(metrics)
    elif isinstance(metrics, list):
        row["available_metrics"] = sorted({
            item["metricId"] for item in metrics
            if isinstance(item, dict) and isinstance(item.get("metricId"), str)
        })
    modules = payload.get("modules", [])
    sections = [payload]
    if isinstance(modules, list):
        sections.extend(section for section in modules if isinstance(section, dict))
    row["dimensions"] = sorted({
        key for section in sections
        if isinstance(section.get("dimensions"), dict)
        for key in section["dimensions"]
    })
    return row


def build_catalog(tasks, records, destination):
    rows = []
    for task in tasks:
        item = records[task["task_id"]]
        rows.append(register(task, item["receipt"], Path(item["workspace"]), destination, item.get("assessment")))
    index = {"schema_version": "analysis.result-catalog.v1", "tasks": rows,
             "status_counts": dict(Counter(row["status"] for row in rows))}
    write(destination / "result_catalog.json", index)
    return index


def stage_inputs(entries, source_root, destination, authorized):
    """Copy only the declared snapshots and bind the scoped Catalog to their bytes."""
    selection = [entry for entry in entries if entry["datasetReference"] in authorized]
    ids = [entry["datasetReference"] for entry in selection]
    if set(ids) != set(authorized) or len(ids) != len(set(ids)):
        raise ValueError("Missing or duplicate authorized Catalog entries")
    if (destination / "input").exists():
        raise ValueError("A trial must be staged in a fresh workspace")
    paths = set()
    for entry in selection:
        file = artifact(source_root, entry["path"])
        relative = file.relative_to(source_root.resolve())
        if relative.parts[0] != "input" or relative.as_posix() != entry["path"]:
            raise ValueError("Snapshot must use its declared path under input")
        if relative in paths or relative.as_posix() == "input/catalog.json":
            raise ValueError("Conflicting input path")
        paths.add(relative)
        content = file.read_bytes()
        if sha256(content).hexdigest() != entry["sha256"]:
            raise ValueError("Snapshot hash mismatch")
        target = destination / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        with target.open("xb") as out:
            out.write(content)
    write(destination / "input/catalog.json", {"datasets": selection})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("plan", type=Path)
    parser.add_argument("catalog", type=Path, help="Authorized input Catalog")
    parser.add_argument("--records", type=Path, help="Local execution and independent assessment records")
    parser.add_argument("--destination", type=Path, help="Result Catalog and artifact directory")
    args = parser.parse_args()
    if bool(args.records) != bool(args.destination):
        parser.error("--records and --destination must be supplied together")
    authorized = {row["datasetReference"] for row in load(args.catalog)["datasets"]}
    tasks = validate_plan(load(args.plan), authorized)
    if args.records:
        build_catalog(tasks, load(args.records), args.destination)
    print(json.dumps({"validated_tasks": len(tasks), "result_catalog_written": bool(args.records)}))


if __name__ == "__main__":
    main()
