"""Make a synthetic Native-format workspace for the data quality example."""

import argparse
from hashlib import sha256
import json
from pathlib import Path


def prepare_sample(workspace, extended=False):
    workspace.mkdir(parents=True, exist_ok=True)
    input_dir = workspace / "input"
    input_dir.mkdir()
    entries = []

    def freeze(path, data):
        target = workspace / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
        file = {"path": path, "size": len(data), "sha256": sha256(data).hexdigest(), "objectVersion": "example-v1"}
        entries.append(file)
        return file

    examples = [
        ("样本账户", [{"region": "华北", "amount": 20}, {"region": "华东", "amount": None}]),
        ("样本事件", [{"status": "正常"}, {"status": "待复核"}, {"status": None}]),
    ]
    if extended:
        examples.extend([
            ("example_accounts", [{"account_id": 1, "group_name": "A"}, {"account_id": 2, "group_name": "B"}]),
            ("example_events", [
                {"account_id": 1, "day": "2026-01-01", "latency": 10},
                {"account_id": 1, "day": "2026-01-02", "latency": 40},
                {"account_id": 2, "day": "2026-01-02", "latency": 20},
            ]),
        ])
    catalog = []
    for index, (name, rows) in enumerate(examples):
        data = "".join(json.dumps(row, ensure_ascii=False) + "\n" for row in rows).encode()
        file = freeze(f"input/data/{index}/sample.jsonl", data)
        catalog.append({"datasetReference": name, "path": file["path"], "format": "JSONL", "inputStatus": "DELIVERED_SNAPSHOT",
                        "rowCount": len(rows), "bytes": file["size"], "sha256": file["sha256"]})
    freeze("input/data/2/data-supply-manifest.json", json.dumps({
        "schemaVersion": "native-data-supply-inventory.v1", "datasets": catalog,
    }, ensure_ascii=False).encode())
    (input_dir / "manifest.json").write_text(json.dumps({
        "schemaVersion": "coding_node_input.v1", "inputSnapshotVersion": "example-snapshot", "files": entries,
    }), encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("workspace", type=Path)
    parser.add_argument("--extended", action="store_true")
    args = parser.parse_args()
    prepare_sample(args.workspace, args.extended)
