#!/usr/bin/env python3
"""Render a submitted report description from verified Native Runtime snapshots."""

import argparse
from hashlib import sha256
from html import escape
import importlib.util
import json
from pathlib import Path

from jsonschema import Draft202012Validator


ROOT = Path(__file__).resolve().parents[1]


def data_helper():
    name = "data-acquisition"
    builtin_hash = sha256(f"builtin:{name}".encode()).hexdigest()[:12]
    staged = ROOT.parent / f"runtime-image-{builtin_hash}-{name}" / "scripts/runtime_jsonl.py"
    source = ROOT.parent / name / "scripts/runtime_jsonl.py"
    path = staged if staged.is_file() else source
    spec = importlib.util.spec_from_file_location("runtime_jsonl", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def to_json(value):
    return json.dumps(value, ensure_ascii=False, indent=2, allow_nan=False).encode("utf-8") + b"\n"


def bind_report(workspace, description_bytes):
    helper = data_helper()
    description = helper.parse_object(description_bytes.decode("utf-8"))
    schema = json.loads((ROOT / "schemas/report.json").read_text(encoding="utf-8"))
    error = next(Draft202012Validator(schema).iter_errors(description), None)
    if error:
        path = "/".join(str(part) for part in error.absolute_path)
        raise ValueError(f"Invalid report description at /{path}: {error.validator}")
    metrics = description.get("metrics", [])
    references = list(dict.fromkeys(
        [name for section in description["sections"] for name in section["evidence_references"]]
        + [metric["dataset_reference"] for metric in metrics]))
    fields = list(dict.fromkeys(metric["field"] for metric in metrics if "field" in metric))
    inventory = helper.summarize(workspace, references, fields)
    datasets = {entry["datasetReference"]: entry for entry in inventory["datasets"]}
    for reference in references:
        item = datasets[reference]
        if item["deliveryStatus"] == "FAILED":
            raise ValueError(f"Unavailable report evidence: {reference} ({item.get('error', 'FAILED')})")
    if inventory["deliveryStatus"] == "FAILED":
        raise ValueError("Runtime did not supply usable business data")
    limitations = description.get("limitations", [])
    if inventory["deliveryStatus"] == "PARTIAL_SUCCESS" and not limitations:
        raise ValueError("Partial Runtime data requires an explicit report limitation")

    computed = []
    for metric in metrics:
        item = datasets[metric["dataset_reference"]]
        if item["rowCount"] == 0 and not item["verifiedEmpty"]:
            raise ValueError(f"Zero is unverified for {item['datasetReference']}")
        measure = metric["measure"]
        if measure == "row_count":
            value = item["rowCount"]
        else:
            counts = item["fieldCounts"][metric["field"]]
            if measure == "null_count" and item["rowCount"] > 0 and counts.get("missing") == item["rowCount"]:
                raise ValueError(f"Cannot count nulls in an absent field: {metric['field']}")
            value = counts.get({"null_count": "null", "missing_count": "missing"}[measure], 0)
        computed.append({**metric, "value": value, "coverage": item["deliveryStatus"]})
    by_name = {metric["name"]: metric for metric in computed}
    if len(by_name) != len(computed):
        raise ValueError("Report metric names must be unique")
    chart_names = description.get("bar_chart", [])
    if any(name not in by_name for name in chart_names):
        raise ValueError("Bar chart refers to an unknown metric")
    if chart_names and len({by_name[name]["measure"] for name in chart_names}) != 1:
        raise ValueError("Bar chart metrics must use the same measure")

    evidence_keys = ("datasetReference", "inputStatus", "deliveryStatus", "rowCount", "verifiedEmpty",
                     "sha256", "filePath", "objectVersion", "reportCitation")
    return {**description, "schemaVersion": "runtime-deterministic-report.v1",
            "status": inventory["deliveryStatus"], "metrics": computed, "limitations": limitations,
            "taskId": inventory["taskId"], "runId": inventory["runId"],
            "inputSnapshotVersion": inventory["inputSnapshotVersion"],
            "evidence": [{key: item[key] for key in evidence_keys} for item in datasets.values()]}


def render_html(report):
    def text(value):
        return escape(str(value))

    numbers = {entry["datasetReference"]: index for index, entry in enumerate(report["evidence"], 1)}

    def link(reference):
        number = numbers[reference]
        return f'<a href="#source-{number}">[{number}]</a>'

    body = [f'<h1>{text(report["title"])}</h1>']
    if report["status"] == "PARTIAL_SUCCESS":
        body.append('<p class="notice">仅基于已交付数据，整体供给不完整。</p>')
    for section in report["sections"]:
        citations = " ".join(link(reference) for reference in section["evidence_references"])
        body.append(f'<section><h2>{text(section["title"])}</h2>'
                    f'<p>{text(section["content"])} {citations}</p></section>')
    if report["metrics"]:
        body.append('<section><h2>快照指标</h2><p>数值仅统计已交付记录。</p><table>'
                    '<thead><tr><th scope="col">指标</th><th scope="col">数量</th>'
                    '<th scope="col">证据</th></tr></thead><tbody>')
        for metric in report["metrics"]:
            body.append(f'<tr><th scope="row">{text(metric["name"])}</th>'
                        f'<td>{metric["value"]}</td><td>{link(metric["dataset_reference"])}</td></tr>')
        body.append('</tbody></table></section>')
    if report.get("bar_chart"):
        by_name = {metric["name"]: metric for metric in report["metrics"]}
        metrics = [by_name[name] for name in report["bar_chart"]]
        maximum = max(1, max(metric["value"] for metric in metrics))
        body.append('<section><h2>快照比较</h2>')
        for metric in metrics:
            label, value = text(metric["name"]), metric["value"]
            body.append(f'<p>{label} <strong>{value}</strong> {link(metric["dataset_reference"])}'
                        f'<meter min="0" max="{maximum}" value="{value}" aria-label="{label}"></meter></p>')
        body.append('</section>')
    if report["limitations"]:
        body.append('<section><h2>局限</h2><ul>')
        body.extend(f'<li>{text(item)}</li>' for item in report["limitations"])
        body.append('</ul></section>')
    body.append('<section><h2>数据证据</h2><ol>')
    for index, source in enumerate(report["evidence"], 1):
        reference = text(source["datasetReference"])
        citation = source["reportCitation"]
        body.append(f'<li id="source-{index}">{reference} · {text(source["inputStatus"])}'
                    f'<br><code>{source["sha256"]}</code>'
                    + (f'<br><code>{text(citation)}</code>' if citation else '') + '</li>')
    body.append('</ol></section>')
    css = (ROOT / "assets/report.css").read_text(encoding="utf-8")
    return ('<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">'
            '<meta name="viewport" content="width=device-width,initial-scale=1">'
            f'<title>{text(report["title"])}</title><style>{css}</style></head>'
            '<body><main>' + "".join(body) + '</main></body></html>\n').encode("utf-8")


def build(workspace, description_file, output):
    workspace, output = workspace.resolve(), output.resolve()
    if workspace / "output" not in output.parents:
        raise ValueError("Use a new report directory below the task output folder")
    description = description_file.read_bytes()
    report = bind_report(workspace, description)
    files = {"report.html": render_html(report), "report.json": to_json(report)}
    receipt = {"schemaVersion": "runtime-report-build-receipt.v1",
               "inputSnapshotVersion": report["inputSnapshotVersion"],
               "descriptionSha256": sha256(description).hexdigest(),
               "files": {name: sha256(content).hexdigest() for name, content in files.items()}}
    output.mkdir(parents=True)
    for name, content in files.items():
        (output / name).write_bytes(content)
    (output / "build_receipt.json").write_bytes(to_json(receipt))
    return receipt


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", type=Path, default=Path("."))
    parser.add_argument("--description", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    try:
        print(to_json(build(args.workspace, args.description, args.output)).decode("utf-8"), end="")
    except (OSError, ValueError, RecursionError) as error:
        parser.exit(2, f"{error}\n")


if __name__ == "__main__":
    main()
