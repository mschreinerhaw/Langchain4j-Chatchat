#!/usr/bin/env python3
"""Verify and summarize JSONL delivered by the existing Native Runtime task."""

import argparse
from collections import Counter
from decimal import Decimal
from hashlib import sha256
import json
from pathlib import Path
import re


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("DUPLICATE_JSON_KEY")
        result[key] = value
    return result


def reject_constant(_):
    raise ValueError("INVALID_JSON_NUMBER")


def parse_object(content):
    value = json.loads(content, object_pairs_hook=unique_object, parse_float=Decimal,
                       parse_constant=reject_constant)
    if not isinstance(value, dict):
        raise ValueError("EXPECTED_JSON_OBJECT")
    return value


def digest_string(value):
    return isinstance(value, str) and re.fullmatch(r"[a-f0-9]{64}", value) is not None


def nonnegative(value):
    return type(value) is int and value >= 0


def input_file(workspace, value):
    if not isinstance(value, str) or "\\" in value or ":" in value:
        raise ValueError("INVALID_INPUT_PATH")
    parts = value.split("/")
    if parts[0] != "input" or len(parts) < 2 or any(p in ("", ".", "..") for p in parts):
        raise ValueError("INVALID_INPUT_PATH")
    file = workspace.joinpath(*parts)
    if file.resolve() != file:
        raise ValueError("SYMLINK_INPUT_PATH")
    return file


def input_inventory(workspace):
    manifest = parse_object(input_file(workspace, "input/manifest.json").read_bytes())
    if manifest.get("schemaVersion") != "coding_node_input.v1":
        raise ValueError("UNSUPPORTED_INPUT_MANIFEST")
    for field in ("taskId", "runId", "inputSnapshotVersion"):
        if not isinstance(manifest.get(field), str) or not manifest[field]:
            raise ValueError("MISSING_SNAPSHOT_IDENTITY")
    if not isinstance(manifest.get("files"), list):
        raise ValueError("INVALID_INPUT_MANIFEST")
    files = {}
    for item in manifest["files"]:
        if not isinstance(item, dict):
            raise ValueError("INVALID_INPUT_FILE")
        path = item.get("path")
        input_file(workspace, path)
        version = item.get("objectVersion")
        if (path in files or not digest_string(item.get("sha256")) or not nonnegative(item.get("size"))
                or not isinstance(version, str) or not version or version == "null"):
            raise ValueError("INVALID_INPUT_FILE")
        files[path] = item
    matches = [name for name in files if name.endswith("/data-supply-manifest.json")]
    if len(matches) != 1:
        raise ValueError("SUPPLY_MANIFEST_MISSING_OR_AMBIGUOUS")
    name = matches[0]
    contents = input_file(workspace, name).read_bytes()
    if len(contents) != files[name]["size"] or sha256(contents).hexdigest() != files[name]["sha256"]:
        raise ValueError("SUPPLY_MANIFEST_INTEGRITY_MISMATCH")
    supply = parse_object(contents)
    if supply.get("schemaVersion") != "native-data-supply-inventory.v1":
        raise ValueError("UNSUPPORTED_SUPPLY_MANIFEST")
    return manifest, files, supply


def kind(value):
    return {type(None): "null", bool: "boolean", int: "integer", Decimal: "number",
            str: "string", list: "array", dict: "object"}[type(value)]


def verify_dataset(workspace, files, entry, fields):
    path, count, size = entry.get("path"), entry.get("rowCount"), entry.get("bytes")
    file = input_file(workspace, path)
    if entry.get("format") != "JSON_LINES" or not path.endswith(".jsonl") or not nonnegative(count):
        raise ValueError("INVALID_DATASET_INVENTORY")
    registered = files.get(path)
    if not registered or not nonnegative(size) or registered["size"] != size or registered["sha256"] != entry.get("sha256"):
        raise ValueError("DATASET_NOT_BOUND_TO_INPUT")
    digest, rows, received = sha256(), 0, 0
    profile = {name: Counter() for name in fields}
    with file.open("rb") as source:
        for line in source:
            received += len(line)
            if received > size:
                raise ValueError("DATASET_SIZE_MISMATCH")
            digest.update(line)
            try:
                row = parse_object(line.decode("utf-8"))
            except (ValueError, RecursionError) as error:
                raise ValueError(f"INVALID_JSONL_ROW:{rows + 1}") from error
            rows += 1
            for field, counts in profile.items():
                counts[kind(row[field]) if field in row else "missing"] += 1
    if received != size or digest.hexdigest() != registered["sha256"]:
        raise ValueError("DATASET_INTEGRITY_MISMATCH")
    if rows != count:
        raise ValueError("DATASET_ROW_COUNT_MISMATCH")

    status = entry.get("inputStatus")
    complete = (status == "VERIFIED_EMPTY_SNAPSHOT" and rows == 0
                or status == "DELIVERED_SNAPSHOT" and rows > 0)
    return {
        "deliveryStatus": "SUCCESS" if complete else "PARTIAL_SUCCESS",
        "inputStatus": status,
        "countAssurance": entry.get("countAssurance"),
        "verifiedEmpty": status == "VERIFIED_EMPTY_SNAPSHOT" and rows == 0,
        "rowCount": rows,
        "sha256": registered["sha256"],
        "filePath": path,
        "objectVersion": registered.get("objectVersion"),
        "reportCitation": entry.get("reportCitation"),
        "fieldCounts": {field: dict(counts) for field, counts in profile.items()},
    }


def summarize(workspace, dataset_references, fields):
    manifest, files, supply = input_inventory(workspace)
    entries = supply.get("datasets")
    if not isinstance(entries, list):
        raise ValueError("INVALID_DATASET_INVENTORY")
    datasets = {}
    paths = set()
    for entry in entries:
        name = entry.get("datasetReference") if isinstance(entry, dict) else None
        if not isinstance(name, str) or not name or name in datasets:
            raise ValueError("INVALID_DATASET_REFERENCE")
        path = entry.get("path")
        input_file(workspace, path)
        if path in paths or not nonnegative(entry.get("rowCount")) or not nonnegative(entry.get("bytes")):
            raise ValueError("INVALID_DATASET_INVENTORY")
        paths.add(path)
        datasets[name] = entry
    for total, per_dataset in (("deliveredRows", "rowCount"), ("deliveredSnapshotBytes", "bytes")):
        if not nonnegative(supply.get(total)) or supply[total] != sum(d[per_dataset] for d in entries):
            raise ValueError("SUPPLY_INVENTORY_TOTAL_MISMATCH")
    selected = dataset_references or list(datasets)
    result = []
    for name in selected:
        try:
            if name not in datasets:
                raise ValueError("DATASET_NOT_IN_SUPPLY_INVENTORY")
            summary = verify_dataset(workspace, files, datasets[name], fields)
        except OSError:
            summary = {"deliveryStatus": "FAILED", "error": "DATASET_FILE_UNAVAILABLE"}
        except ValueError as error:
            summary = {"deliveryStatus": "FAILED", "error": str(error)}
        result.append({"datasetReference": name, **summary})
    facts = supply.get("supplyFacts")
    upstream_incomplete = isinstance(facts, dict) and facts.get("deliveryComplete") is False
    available = [item for item in result if item["deliveryStatus"] != "FAILED"]
    if not available or (isinstance(facts, dict) and facts.get("businessDataAvailable") is False):
        status = "FAILED"
    elif upstream_incomplete or any(item["deliveryStatus"] != "SUCCESS" for item in result):
        status = "PARTIAL_SUCCESS"
    else:
        status = "SUCCESS"
    return {"schemaVersion": "runtime-jsonl-summary.v1", "deliveryStatus": status,
            "taskId": manifest["taskId"], "runId": manifest["runId"],
            "inputSnapshotVersion": manifest["inputSnapshotVersion"],
            "supplyFacts": facts, "datasets": result}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", type=Path, default=Path("."))
    parser.add_argument("--dataset", action="append", default=[], help="Exact dataset reference, repeatable")
    parser.add_argument("--field", action="append", default=[], help="Exact field to profile, repeatable")
    args = parser.parse_args()
    try:
        summary = summarize(args.workspace.resolve(), list(dict.fromkeys(args.dataset)), tuple(dict.fromkeys(args.field)))
    except (OSError, ValueError, RecursionError) as error:
        code = error.args[0] if type(error) is ValueError else "INPUT_INVENTORY_UNREADABLE"
        summary = {"schemaVersion": "runtime-jsonl-summary.v1", "deliveryStatus": "FAILED", "error": code}
    print(json.dumps(summary, ensure_ascii=False, default=str))
    return 2 if summary["deliveryStatus"] == "FAILED" else 0


if __name__ == "__main__":
    raise SystemExit(main())
